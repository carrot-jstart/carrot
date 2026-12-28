package org.jstart.carrot.scheduling.support;

import com.google.protobuf.Empty;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.stub.StreamObserver;
import org.jstart.carrot.scheduling.SchedulingAdmin;
import org.jstart.carrot.scheduling.SchedulingAdminServiceGrpc;
import org.jstart.carrot.scheduling.SchedulingUnit;
import org.jstart.carrot.scheduling.config.SchedulingAdminConfig;
import org.jstart.carrot.scheduling.constant.EResultCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 调度中心 gRPC 客户端。
 * <p>
 * 每个 admin 节点各持一条 channel：切换节点不会 shutdown 别的组件正在用的心跳流
 * （单 channel 版本里 {@code switchTo} 会关闭共享 channel，导致心跳流被自己踢掉、
 * 每轮都重连）。
 * </p>
 */
public class SchedulingClient implements DisposableBean {
    private static final Logger logger = LoggerFactory.getLogger(SchedulingClient.class);

    private final SchedulingAdminConfig properties;
    private final Object channelLock = new Object();
    private final ConcurrentMap<HostPort, NodeChannel> channels = new ConcurrentHashMap<>();
    private final boolean allowLoopbackNode;

    private volatile List<HostPort> knownServerNodes = List.of();
    private volatile HostPort currentNode;

    public SchedulingClient(SchedulingAdminConfig properties) {
        this.properties = properties;
        this.allowLoopbackNode = parseServerAddrSeeds(properties.getServerAddr())
                .stream()
                .anyMatch(node -> isLoopback(node.host()));
    }

    @Override
    public void destroy() throws Exception {
        closeChannel();
    }

    /**
     * 打开心跳双向流
     */
    public StreamObserver<SchedulingAdmin.HeartbeatRequest> openHeartbeatStream(
            StreamObserver<SchedulingAdmin.Reply> responseObserver) {
        return asyncStub(currentNode).heartbeat(responseObserver);
    }

    /**
     * 关闭全部 channel（仅销毁/彻底重置时使用）。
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
     * 刷新服务端节点列表。
     * <p>
     * 以 server-addr 作为种子节点，向其中一个节点获取集群节点列表并合并去重。
     * </p>
     *
     * @return 最新的服务端节点列表（不可变）
     */
    public List<HostPort> refreshServerNodes() {
        List<HostPort> seeds = parseServerAddrSeeds(properties.getServerAddr());
        if (seeds.isEmpty()) {
            throw new IllegalStateException("spring.cloud.carrot.scheduling.server-addr is required");
        }
        List<HostPort> merged = new ArrayList<>(seeds);

        for (HostPort seed : seeds) {
            try {
                SchedulingAdmin.AdminNodeList response =
                        blockingStub(seed).getAdminNodes(Empty.getDefaultInstance());
                for (SchedulingAdmin.AdminNode node : response.getAdminNodeList()) {
                    if (node.getIp().isBlank() || node.getPort() <= 0) {
                        continue;
                    }
                    HostPort candidate = new HostPort(node.getIp(), node.getPort());
                    // 服务端返回的 127.0.0.1 / 0.0.0.0 是它对自身的视角，客户端连过去必然 refused
                    if (!isUsable(candidate)) {
                        logger.debug("carrot scheduling ignore unusable admin node: {}", candidate);
                        continue;
                    }
                    merged.add(candidate);
                }
                break;
            } catch (Exception e) {
                logger.debug("carrot scheduling getAdminNodes failed on {}: {}", seed, e.getMessage());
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
            throw new IllegalStateException("No carrot scheduling admin node available");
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

    public SchedulingAdmin.Reply register(SchedulingAdmin.ServiceKey serviceKey,
            List<SchedulingUnit> schedulingUnitList) {
        SchedulingAdmin.RegisterUnitListRequest request = SchedulingAdmin.RegisterUnitListRequest.newBuilder()
                .setAccessToken(nullToEmpty(properties.getAccessToken()))
                .setServiceKey(serviceKey)
                .addAllUnitList(schedulingUnitList.stream()
                        .map(unit -> SchedulingAdmin.Unit.newBuilder()
                                .setName(unit.getName())
                                .setType(unit.getType().getValue())
                                .setTypeValue(unit.getTypeValue())
                                .build())
                        .toList()
                )
                .build();
        try {
            return blockingStub(currentNode).registerUnitList(request);
        } catch (Exception e) {
            logger.warn("carrot scheduling register failed: {}", e.getMessage());
            return SchedulingAdmin.Reply.newBuilder()
                    .setCode(EResultCode.FAILED.getCode())
                    .setMessage(e.getMessage())
                    .setData("")
                    .build();
        }
    }

    public void sendTaskReturn(String taskId, Integer code, String message, String s, List<String> strings) {
        SchedulingAdmin.TaskReceiptRequest request = SchedulingAdmin.TaskReceiptRequest.newBuilder()
                .setAccessToken(nullToEmpty(properties.getAccessToken()))
                .setTaskId(taskId)
                .setCode(code)
                .setMessage(message)
                .setData(null != s ? s : "")
                .addAllRecords(strings)
                .build();
        try {
            blockingStub(currentNode).taskReceipt(request);
        } catch (Exception e) {
            logger.warn("carrot scheduling sendTaskReturn failed: {}", e.getMessage());
        }
    }

    private List<HostPort> candidateNodes(HostPort preferred) {
        List<HostPort> nodes = knownServerNodes;
        if (nodes == null || nodes.isEmpty()) {
            try {
                nodes = refreshServerNodes();
            } catch (Exception e) {
                logger.debug("carrot scheduling refresh admin nodes failed: {}", e.getMessage());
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

    private SchedulingAdminServiceGrpc.SchedulingAdminServiceBlockingStub blockingStub(HostPort node) {
        return channel(node == null ? requireNode() : node).blockingStub;
    }

    private SchedulingAdminServiceGrpc.SchedulingAdminServiceStub asyncStub(HostPort node) {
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
        private final SchedulingAdminServiceGrpc.SchedulingAdminServiceBlockingStub blockingStub;
        private final SchedulingAdminServiceGrpc.SchedulingAdminServiceStub asyncStub;

        private NodeChannel(HostPort node) {
            this.channel = ManagedChannelBuilder.forAddress(node.host(), node.port())
                    .usePlaintext()
                    .build();
            this.blockingStub = SchedulingAdminServiceGrpc.newBlockingStub(channel);
            this.asyncStub = SchedulingAdminServiceGrpc.newStub(channel);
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

    private static List<HostPort> dedup(List<HostPort> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        List<HostPort> out = new ArrayList<>();
        for (HostPort node : nodes) {
            if (node != null && !out.contains(node)) {
                out.add(node);
            }
        }
        return out;
    }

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
}
