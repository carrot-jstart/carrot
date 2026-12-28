package org.jstart.carrot.discovery.support;

import com.google.protobuf.Empty;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.StreamObserver;
import org.jstart.carrot.discovery.EResultCode;
import org.jstart.carrot.discovery.config.DiscoveryConfig;
import org.jstart.carrot.discovery.grpc.Discovery;
import org.jstart.carrot.discovery.grpc.DiscoveryServiceGrpc;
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
import java.util.function.Consumer;

/**
 * Carrot Discovery gRPC 客户端。
 * <p>
 * 提供服务注册/注销、心跳流、实例查询与订阅等能力，并支持在多个服务端节点之间随机切换。
 * </p>
 * <p>
 * 每个服务端节点各自持有一条 gRPC channel：切换节点只改写"下一次用哪个节点"，
 * 不会 shutdown 其它调用方正在使用的心跳流/订阅流（否则每个心跳周期都会把
 * 已建立的流踢成 {@code UNAVAILABLE: Channel shutdownNow invoked}）。
 * </p>
 */
public class CarrotDiscoveryClient implements DisposableBean {
    private static final Logger logger = LoggerFactory.getLogger(CarrotDiscoveryClient.class);

    private final DiscoveryConfig discoveryConfig;
    private final Object channelLock = new Object();
    private final ConcurrentMap<HostPort, NodeChannel> channels = new ConcurrentHashMap<>();
    private final boolean allowLoopbackNode;

    private volatile List<HostPort> knownServerNodes = List.of();
    private volatile HostPort currentNode;

    /**
     * @param discoveryConfig discovery 客户端配置
     */
    public CarrotDiscoveryClient(DiscoveryConfig discoveryConfig) {
        this.discoveryConfig = Objects.requireNonNull(discoveryConfig, "discoveryConfig");
        List<HostPort> seeds = parseServerAddrSeeds(discoveryConfig.getServerAddr());
        // 种子就是本机地址时（本机起 console），才允许使用 127.0.0.1 这类节点
        this.allowLoopbackNode = seeds.stream().anyMatch(node -> isLoopback(node.host()));
        refreshServerNodes();
        switchToRandomServerNode();
    }

    /**
     * 注册服务实例。
     *
     * @param serviceKey 服务标识
     * @param instance   实例信息
     * @return 执行结果
     */
    public Discovery.Reply register(Discovery.ServiceKey serviceKey, Discovery.Instance instance) {
        Discovery.RegisterRequest request = Discovery.RegisterRequest.newBuilder()
                .setAccessToken(nullToEmpty(discoveryConfig.getAccessToken()))
                .setService(serviceKey)
                .setInstance(instance)
                .build();
        try {
            return blockingStub(currentNode).register(request);
        } catch (Exception e) {
            logger.warn("carrot discovery register failed: {}", e.getMessage());
            return Discovery.Reply.newBuilder()
                    .setCode(EResultCode.FAILED.getCode())
                    .setMessage(e.getMessage())
                    .setData("")
                    .build();
        }
    }

    /**
     * 打开心跳双向流。
     *
     * @param responseObserver 服务端响应观察者
     * @return 用于写入 HeartbeatRequest 的 StreamObserver
     */
    public StreamObserver<Discovery.HeartbeatRequest> openHeartbeatStream(
            StreamObserver<Discovery.Reply> responseObserver) {
        return asyncStub(currentNode).heartbeatStream(responseObserver);
    }

    /**
     * 注销服务实例。
     *
     * @param serviceKey 服务标识
     * @param instanceId 实例 ID
     * @param ip         实例 IP
     * @param port       实例端口
     * @return 执行结果
     */
    public Discovery.Reply deregister(Discovery.ServiceKey serviceKey, String instanceId, String ip, int port) {
        Discovery.DeregisterRequest request = Discovery.DeregisterRequest.newBuilder()
                .setAccessToken(nullToEmpty(discoveryConfig.getAccessToken()))
                .setService(serviceKey)
                .setInstanceId(nullToEmpty(instanceId))
                .setIp(nullToEmpty(ip))
                .setPort(port)
                .build();
        try {
            return blockingStub(currentNode).deregister(request);
        } catch (Exception e) {
            logger.warn("carrot discovery deregister failed: {}", e.getMessage());
            return Discovery.Reply.newBuilder()
                    .setCode(EResultCode.FAILED.getCode())
                    .setMessage(e.getMessage())
                    .setData("")
                    .build();
        }
    }

    /**
     * 查询服务实例列表。
     *
     * @param serviceKey  服务标识
     * @param onlyHealthy 是否只返回健康实例
     * @return 查询响应
     */
    public Discovery.ListInstancesResponse listInstances(Discovery.ServiceKey serviceKey, boolean onlyHealthy) {
        Discovery.ListInstancesRequest request = Discovery.ListInstancesRequest.newBuilder()
                .setAccessToken(nullToEmpty(discoveryConfig.getAccessToken()))
                .setService(serviceKey)
                .build();
        String lastError = "no carrot server node available";
        for (HostPort node : candidateNodes(currentNode)) {
            try {
                return blockingStub(node).listInstances(request);
            } catch (Exception e) {
                lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                logger.debug("carrot discovery listInstances failed on {}: {}", node, lastError);
            }
        }
        logger.warn("carrot discovery listInstances failed on all nodes: {}", lastError);
        return Discovery.ListInstancesResponse.newBuilder()
                .setCode(EResultCode.FAILED.getCode())
                .setMessage(lastError)
                .setVersion(0)
                .build();
    }

    /**
     * 订阅服务实例变更。
     *
     * @param serviceKey  服务标识
     * @param onlyHealthy 是否只订阅健康实例
     * @param onChange    变更回调（收到事件时回调实例列表）
     * @return 可关闭的订阅句柄，调用 close 取消订阅
     */
    public AutoCloseable subscribe(Discovery.ServiceKey serviceKey, boolean onlyHealthy,
            Consumer<List<Discovery.Instance>> onChange) {
        Objects.requireNonNull(serviceKey, "serviceKey");
        Objects.requireNonNull(onChange, "onChange");

        Discovery.SubscribeRequest request = Discovery.SubscribeRequest.newBuilder()
                .setAccessToken(nullToEmpty(discoveryConfig.getAccessToken()))
                .setService(serviceKey)
                .setSinceVersion(0)
                .setOnlyHealthy(onlyHealthy)
                .build();

        // 订阅流绑定在具体 channel 上；切换节点只影响后续新订阅，不动已有的流
        NodeChannel nodeChannel = channel(currentNode);
        ClientCall<Discovery.SubscribeRequest, Discovery.ServiceEvent> call =
                nodeChannel.channel.newCall(DiscoveryServiceGrpc.getSubscribeMethod(), CallOptions.DEFAULT);
        ClientCall<Discovery.SubscribeRequest, Discovery.ServiceEvent> finalCall = call;
        ClientCalls.asyncServerStreamingCall(call, request, new StreamObserver<>() {
            @Override
            public void onNext(Discovery.ServiceEvent value) {
                if (value.getCode() == EResultCode.SUCCESS.getCode()) {
                    onChange.accept(value.getInstancesList());
                }
            }

            @Override
            public void onError(Throwable t) {
                logger.warn("carrot discovery subscribe error: {}", t.getMessage());
            }

            @Override
            public void onCompleted() {
            }
        });

        return () -> finalCall.cancel("client cancel", null);
    }

    /**
     * 刷新服务端节点列表。
     * <p>
     * 以 server-addr 作为种子节点，向其中一个节点获取集群节点列表并合并去重。
     * </p>
     *
     * @return 最新的服务端节点列表（不可变）
     */
    public List<HostPort> refreshServerNodes() {
        List<HostPort> seeds = parseServerAddrSeeds(discoveryConfig.getServerAddr());
        if (seeds.isEmpty()) {
            throw new IllegalStateException("spring.cloud.carrot.discovery.server-addr is required");
        }
        List<HostPort> merged = new ArrayList<>(seeds);

        for (HostPort seed : seeds) {
            try {
                Discovery.ServerListResponse response = blockingStub(seed).getServerList(Empty.getDefaultInstance());
                if (response.getCode() == EResultCode.SUCCESS.getCode() && response.getNodesCount() > 0) {
                    for (Discovery.ServerNode node : response.getNodesList()) {
                        if (node.getHost() == null || node.getHost().isBlank() || node.getPort() <= 0) {
                            continue;
                        }
                        HostPort candidate = new HostPort(node.getHost(), node.getPort());
                        // 服务端返回的 127.0.0.1 / 0.0.0.0 是它对自身的视角，客户端连过去必然 refused
                        if (!isUsable(candidate)) {
                            logger.debug("carrot discovery ignore unusable server node: {}", candidate);
                            continue;
                        }
                        merged.add(candidate);
                    }
                    break;
                }
            } catch (Exception e) {
                logger.debug("carrot discovery getServerList failed on {}: {}", seed, e.getMessage());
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
            throw new IllegalStateException("No carrot server node available");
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

    /**
     * 待尝试的节点列表：优先 {@code preferred}，其余随机打散。
     */
    private List<HostPort> candidateNodes(HostPort preferred) {
        List<HostPort> nodes = knownServerNodes;
        if (nodes == null || nodes.isEmpty()) {
            try {
                nodes = refreshServerNodes();
            } catch (Exception e) {
                logger.debug("carrot discovery refresh server nodes failed: {}", e.getMessage());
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
        switchToRandomServerNode();
        return currentNode;
    }

    private DiscoveryServiceGrpc.DiscoveryServiceBlockingStub blockingStub(HostPort node) {
        return channel(node == null ? requireNode() : node).blockingStub;
    }

    private DiscoveryServiceGrpc.DiscoveryServiceStub asyncStub(HostPort node) {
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
        private final DiscoveryServiceGrpc.DiscoveryServiceBlockingStub blockingStub;
        private final DiscoveryServiceGrpc.DiscoveryServiceStub asyncStub;

        private NodeChannel(HostPort node) {
            this.channel = ManagedChannelBuilder.forAddress(node.host(), node.port())
                    .usePlaintext()
                    .build();
            this.blockingStub = DiscoveryServiceGrpc.newBlockingStub(channel);
            this.asyncStub = DiscoveryServiceGrpc.newStub(channel);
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
