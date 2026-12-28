package org.jstart.carrot.config.support;

import com.google.protobuf.Empty;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.stub.StreamObserver;
import org.jstart.carrot.config.EResultCode;
import org.jstart.carrot.config.comm.ServerKey;
import org.jstart.carrot.config.config.CarrotConfigProperties;
import org.jstart.carrot.config.grpc.Config;
import org.jstart.carrot.config.grpc.ConfigServiceGrpc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Carrot Config gRPC 客户端。
 * <p>
 * 负责与 Config Server 建立 gRPC 连接，并提供读取/发布/监听配置等能力。
 * 内部维护服务器节点列表，并支持随机切换节点以实现简单的容错。
 * </p>
 * <p>
 * 每个服务端节点各持一条 channel：切换节点不会 shutdown 别的调用方正在用的监听流
 * （单 channel 版本里 {@code switchTo} 会关闭共享 channel，watch 流会被自己踢掉）。
 * </p>
 */
public class CarrotConfigClient implements DisposableBean {
    private static final Logger logger = LoggerFactory.getLogger(CarrotConfigClient.class);

    private final CarrotConfigProperties properties;
    private final Object channelLock = new Object();
    private final ConcurrentMap<HostPort, NodeChannel> channels = new ConcurrentHashMap<>();
    private final boolean allowLoopbackNode;

    private volatile List<HostPort> knownServerNodes = List.of();
    private volatile HostPort currentNode;

    /**
     * 创建客户端并初始化可用的服务端节点列表。
     *
     * @param properties 配置属性
     */
    public CarrotConfigClient(CarrotConfigProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.allowLoopbackNode = parseServerAddrSeeds(properties.getServerAddr())
                .stream()
                .anyMatch(node -> isLoopback(node.host()));
    }

    /**
     * 获取指定 Key 的配置内容。
     *
     * @param key 配置 Key（namespace/group/dataId）
     * @return 配置响应（失败时返回带错误码与消息的响应对象）
     */
    public Config.ConfigResponse getConfig(ServerKey key) {
        Config.GetConfigRequest request = Config.GetConfigRequest.newBuilder()
                .setAccessToken(nullToEmpty(properties.getAccessToken()))
                .setKey(Config.ConfigKey.newBuilder()
                        .setNamespace(key.namespace())
                        .setGroup(key.group())
                        .setDataId(key.dataId())
                        .build()
                )
                .build();
        try {
            return blockingStub(currentNode).getConfig(request);
        } catch (Exception e) {
            logger.warn("carrot config getConfig failed: {}", e.getMessage());
            return Config.ConfigResponse.newBuilder()
                    .setCode(EResultCode.FAILED.getCode())
                    .setMessage(e.getMessage())
                    .setKey(request.getKey())
                    .build();
        }
    }

    /**
     * 发布配置内容到配置中心。
     *
     * @param key         配置 Key（namespace/group/dataId）
     * @param content     配置文本
     * @param contentType 内容类型（例如 text/yaml、text/plain 等）
     * @return 发布结果
     */
    public EResultCode publishConfig(ServerKey key, String content, String contentType) {
        Config.PublishConfigRequest request = Config.PublishConfigRequest.newBuilder()
                .setAccessToken(nullToEmpty(properties.getAccessToken()))
                .setKey(Config.ConfigKey.newBuilder()
                        .setNamespace(key.namespace())
                        .setGroup(key.group())
                        .setDataId(key.dataId())
                        .build()
                )
                .setContent(content == null ? "" : content)
                .setContentType(contentType == null ? "" : contentType)
                .build();
        try {
            Config.Reply reply = blockingStub(currentNode).publishConfig(request);
            return EResultCode.getByCode(reply.getCode());
        } catch (Exception e) {
            logger.warn("carrot config publishConfig failed: {}", e.getMessage());
            return EResultCode.FAILED;
        }
    }

    /**
     * 打开配置监听的双向流（请求流由调用方写入，响应流由服务端推送）。
     *
     * @param responseObserver 响应观察者
     * @return 用于写入 WatchRequest 的 StreamObserver
     */
    public StreamObserver<Config.WatchRequest> openWatchStream(StreamObserver<Config.WatchResponse> responseObserver) {
        return asyncStub(currentNode).watch(responseObserver);
    }

    /**
     * 刷新服务端节点列表。
     * <p>
     * 以 {@code spring.cloud.carrot.config.server-addr} 作为种子节点，尝试从服务端获取集群节点列表并合并去重。
     * </p>
     *
     * @return 最新的服务端节点列表（不可变）
     */
    public List<HostPort> refreshServerNodes() {
        List<HostPort> seeds = parseServerAddrSeeds(properties.getServerAddr());
        if (seeds.isEmpty()) {
            throw new IllegalStateException("spring.cloud.carrot.config.server-addr is required");
        }
        List<HostPort> merged = new ArrayList<>(seeds);

        for (HostPort seed : seeds) {
            try {
                Config.ServerListResponse response = blockingStub(seed).getServerList(Empty.getDefaultInstance());
                if (response.getCode() == EResultCode.SUCCESS.getCode() && response.getNodesCount() > 0) {
                    for (Config.ServerNode node : response.getNodesList()) {
                        if (node.getHost() == null || node.getHost().isBlank() || node.getPort() <= 0) {
                            continue;
                        }
                        HostPort candidate = new HostPort(node.getHost(), node.getPort());
                        // 服务端返回的 127.0.0.1 / 0.0.0.0 是它对自身的视角，客户端连过去必然 refused
                        if (!isUsable(candidate)) {
                            logger.debug("carrot config ignore unusable server node: {}", candidate);
                            continue;
                        }
                        merged.add(candidate);
                    }
                    break;
                }
            } catch (Exception e) {
                logger.debug("carrot config getServerList failed on {}: {}", seed, e.getMessage());
            }
        }

        this.knownServerNodes = Collections.unmodifiableList(sanitize(merged));
        return knownServerNodes;
    }

    /**
     * 随机切换到一个服务端节点。
     *
     * @return 选中的节点
     */
    public HostPort switchToRandomServerNode() {
        List<HostPort> nodes = knownServerNodes;
        if (nodes == null || nodes.isEmpty()) {
            nodes = refreshServerNodes();
        }
        if (nodes.isEmpty()) {
            throw new IllegalStateException("No carrot config server node available");
        }
        HostPort selected = nodes.get(ThreadLocalRandom.current().nextInt(nodes.size()));
        currentNode = selected;
        return selected;
    }

    /**
     * 在排除某个节点的前提下，随机切换到另一个节点（用于失败重试场景）。
     *
     * @param excluded 需要排除的节点
     * @return 选中的节点
     */
    public HostPort switchToNextRandomServerNode(HostPort excluded) {
        List<HostPort> nodes = knownServerNodes;
        if (nodes == null || nodes.isEmpty()) {
            nodes = refreshServerNodes();
        }
        if (nodes.size() == 1) {
            currentNode = nodes.get(0);
            return currentNode;
        }
        HostPort selected = null;
        for (HostPort candidate : candidateNodes(excluded)) {
            if (!candidate.equals(excluded)) {
                selected = candidate;
                break;
            }
        }
        currentNode = selected == null ? nodes.get(0) : selected;
        return currentNode;
    }

    /**
     * 获取当前正在使用的服务端节点。
     *
     * @return 当前节点
     */
    public HostPort getCurrentNode() {
        return currentNode;
    }

    /**
     * Spring 容器销毁时关闭连接。
     */
    @Override
    public void destroy() {
        closeChannel();
    }

    /**
     * 关闭全部 gRPC Channel 并清空 Stub（仅销毁场景使用）。
     */
    public void closeChannel() {
        synchronized (channelLock) {
            for (Map.Entry<HostPort, NodeChannel> entry : channels.entrySet()) {
                entry.getValue().close();
            }
            channels.clear();
        }
    }

    private List<HostPort> candidateNodes(HostPort preferred) {
        List<HostPort> nodes = knownServerNodes;
        if (nodes == null || nodes.isEmpty()) {
            try {
                nodes = refreshServerNodes();
            } catch (Exception e) {
                logger.debug("carrot config refresh server nodes failed: {}", e.getMessage());
            }
        }
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        List<HostPort> ordered = new ArrayList<>(nodes.size());
        if (preferred != null && nodes.contains(preferred)) {
            ordered.add(preferred);
        }
        List<HostPort> rest = new ArrayList<>(nodes);
        if (preferred != null) {
            rest.remove(preferred);
        }
        Collections.shuffle(rest, ThreadLocalRandom.current());
        ordered.addAll(rest);
        return ordered;
    }

    private HostPort requireNode() {
        HostPort node = currentNode;
        if (node != null) {
            return node;
        }
        return switchToRandomServerNode();
    }

    private ConfigServiceGrpc.ConfigServiceBlockingStub blockingStub(HostPort node) {
        return channel(node == null ? requireNode() : node).blockingStub;
    }

    private ConfigServiceGrpc.ConfigServiceStub asyncStub(HostPort node) {
        return channel(node == null ? requireNode() : node).asyncStub;
    }

    private NodeChannel channel(HostPort node) {
        HostPort target = node == null ? requireNode() : node;
        NodeChannel existing = channels.get(target);
        if (existing != null && existing.isUsable()) {
            return existing;
        }
        synchronized (channelLock) {
            existing = channels.get(target);
            if (existing != null && existing.isUsable()) {
                return existing;
            }
            if (existing != null) {
                existing.close();
            }
            NodeChannel created = new NodeChannel(target);
            channels.put(target, created);
            return created;
        }
    }


    private boolean isUsable(HostPort node) {
        if (node == null || node.host() == null || node.host().isBlank() || node.port() <= 0) {
            return false;
        }
        String host = node.host().trim();
        if ("0.0.0.0".equals(host) || "::".equals(host) || "[::]".equals(host)) {
            return false;
        }
        return allowLoopbackNode || !isLoopback(host);
    }

    private List<HostPort> sanitize(List<HostPort> nodes) {
        List<HostPort> out = new ArrayList<>();
        for (HostPort node : nodes) {
            if (isUsable(node) && !out.contains(node)) {
                out.add(node);
            }
        }
        if (out.isEmpty()) {
            out.addAll(dedup(nodes));
        }
        return out;
    }

    private static boolean isLoopback(String host) {
        if (host == null) {
            return false;
        }
        String value = host.trim().toLowerCase();
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        return "localhost".equals(value)
                || "127.0.0.1".equals(value)
                || "::1".equals(value)
                || "0:0:0:0:0:0:0:1".equals(value)
                || value.startsWith("127.");
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static final class NodeChannel {
        private final ManagedChannel channel;
        private final ConfigServiceGrpc.ConfigServiceBlockingStub blockingStub;
        private final ConfigServiceGrpc.ConfigServiceStub asyncStub;

        private NodeChannel(HostPort node) {
            this.channel = ManagedChannelBuilder.forAddress(node.host(), node.port())
                    .usePlaintext()
                    .build();
            this.blockingStub = ConfigServiceGrpc.newBlockingStub(channel);
            this.asyncStub = ConfigServiceGrpc.newStub(channel);
        }

        private boolean isUsable() {
            return channel != null && !channel.isShutdown() && !channel.isTerminated();
        }

        private void close() {
            if (channel != null && !channel.isShutdown()) {
                try {
                    channel.shutdownNow();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * host:port 形式的服务端节点描述。
     *
     * @param host 主机名或 IP
     * @param port 端口
     */
    public record HostPort(String host, int port) {
        /**
         * 解析 {@code host:port} 字符串为 HostPort。
         *
         * @param serverAddr {@code host:port} 字符串
         * @return 解析后的 HostPort
         */
        static HostPort parse(String serverAddr) {
            String value = serverAddr.trim();
            int idx = value.lastIndexOf(':');
            if (idx <= 0 || idx == value.length() - 1) {
                throw new IllegalArgumentException("Invalid server-addr: " + serverAddr);
            }
            String host = value.substring(0, idx).trim();
            int port;
            try {
                port = Integer.parseInt(value.substring(idx + 1).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid server-addr: " + serverAddr);
            }
            if (port <= 0 || port > 65535) {
                throw new IllegalArgumentException("Invalid server-addr: " + serverAddr);
            }
            return new HostPort(host, port);
        }
    }

    /**
     * 解析 server-addr 配置为节点列表。
     *
     * @param serverAddr 以逗号分隔的 {@code host:port} 列表
     * @return 节点列表
     */
    private static List<HostPort> parseServerAddrSeeds(String serverAddr) {
        if (serverAddr == null || serverAddr.isBlank()) {
            return List.of();
        }
        List<HostPort> list = new ArrayList<>();
        for (String item : serverAddr.split(",")) {
            String value = item.trim();
            if (value.isEmpty()) {
                continue;
            }
            list.add(HostPort.parse(value));
        }
        return list;
    }

    /**
     * 对节点列表去重并过滤空值。
     *
     * @param list 原始列表
     * @return 去重后的列表
     */
    private static List<HostPort> dedup(List<HostPort> list) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<HostPort> out = new ArrayList<>();
        for (HostPort hp : list) {
            if (hp == null) {
                continue;
            }
            if (!out.contains(hp)) {
                out.add(hp);
            }
        }
        return out;
    }
}
