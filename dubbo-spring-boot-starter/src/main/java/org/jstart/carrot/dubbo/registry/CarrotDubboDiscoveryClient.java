package org.jstart.carrot.dubbo.registry;

import com.google.protobuf.Empty;
import io.grpc.ManagedChannel;
import io.grpc.stub.StreamObserver;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NegotiationType;
import org.apache.dubbo.common.URL;
import org.jstart.carrot.discovery.grpc.Discovery;
import org.jstart.carrot.discovery.grpc.DiscoveryServiceGrpc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Dubbo Carrot registry 所使用的 Discovery gRPC 客户端。
 * <p>
 * 每个服务端节点各自持有一条 gRPC channel：切换节点只影响发起切换的调用方，
 * 不会像单 channel 版本那样 shutdown 掉别的 RegistrationState 正在用的心跳流
 * （那种实现会让所有服务每个心跳周期互相踢一次，日志里恒定刷
 * {@code carrot dubbo heartbeat stream error: UNAVAILABLE: Channel shutdownNow invoked}）。
 * </p>
 */
final class CarrotDubboDiscoveryClient {
    private static final Logger logger = LoggerFactory.getLogger(CarrotDubboDiscoveryClient.class);

    private final URL registryUrl;
    private final String accessToken;
    private final Object channelLock = new Object();
    private final ConcurrentMap<HostPort, NodeChannel> channels = new ConcurrentHashMap<>();
    private final boolean allowLoopbackNode;
    private volatile NegotiationType negotiationType = NegotiationType.PLAINTEXT;

    private volatile List<HostPort> knownServerNodes;
    private volatile HostPort currentNode;

    CarrotDubboDiscoveryClient(URL registryUrl) {
        this.registryUrl = Objects.requireNonNull(registryUrl, "registryUrl");
        this.accessToken = registryUrl.getParameter("accessToken", "");
        List<HostPort> seeds = parseSeedNodes(registryUrl);
        if (seeds.isEmpty()) {
            throw new IllegalArgumentException("Invalid carrot registry address: " + registryUrl);
        }
        // 种子就是本机地址时（本机起 console），才允许使用 127.0.0.1 这类节点
        this.allowLoopbackNode = seeds.stream().anyMatch(node -> isLoopback(node.host()));
        this.knownServerNodes = sanitize(seeds);
        this.currentNode = this.knownServerNodes.get(0);
    }

    Discovery.Reply register(Discovery.ServiceKey serviceKey, Discovery.Instance instance) {
        return register(currentNode, serviceKey, instance);
    }

    /**
     * 在指定节点上注册实例。失败时只丢弃该节点的 channel，不牵连其它节点上的连接。
     */
    Discovery.Reply register(HostPort node, Discovery.ServiceKey serviceKey, Discovery.Instance instance) {
        HostPort target = requireNode(node);
        Discovery.RegisterRequest request = Discovery.RegisterRequest.newBuilder()
                .setAccessToken(accessToken)
                .setService(serviceKey)
                .setInstance(instance)
                .build();
        try {
            return blockingStub(target).register(request);
        } catch (Exception e) {
            Exception ex = e;
            if (maybeSwitchToPlaintextUpgrade(ex)) {
                try {
                    return blockingStub(target).register(request);
                } catch (Exception e2) {
                    ex = e2;
                }
            }
            logger.warn("carrot dubbo register failed on {}: {}", target, ex.getMessage());
            return failedReply(ex.getMessage() == null ? "register failed" : ex.getMessage());
        }
    }

    Discovery.Reply deregister(Discovery.ServiceKey serviceKey, String instanceId, String ip, int port) {
        HostPort target = requireNode(currentNode);
        Discovery.DeregisterRequest request = Discovery.DeregisterRequest.newBuilder()
                .setAccessToken(accessToken)
                .setService(serviceKey)
                .setInstanceId(instanceId == null ? "" : instanceId)
                .setIp(ip == null ? "" : ip)
                .setPort(port)
                .build();
        try {
            return blockingStub(target).deregister(request);
        } catch (Exception e) {
            Exception ex = e;
            if (maybeSwitchToPlaintextUpgrade(ex)) {
                try {
                    return blockingStub(target).deregister(request);
                } catch (Exception e2) {
                    ex = e2;
                }
            }
            logger.warn("carrot dubbo deregister failed on {}: {}", target, ex.getMessage());
            return failedReply(ex.getMessage() == null ? "deregister failed" : ex.getMessage());
        }
    }

    /**
     * 查询实例列表：当前节点不可用时依次换其它节点，全都不通才返回失败。
     */
    Discovery.ListInstancesResponse listInstances(Discovery.ServiceKey serviceKey) {
        Discovery.ListInstancesRequest request = Discovery.ListInstancesRequest.newBuilder()
                .setAccessToken(accessToken)
                .setService(serviceKey)
                .build();
        String lastError = "no carrot server node available";
        for (HostPort node : candidateNodes(currentNode)) {
            try {
                return blockingStub(node).listInstances(request);
            } catch (Exception e) {
                Exception ex = e;
                if (maybeSwitchToPlaintextUpgrade(ex)) {
                    try {
                        return blockingStub(node).listInstances(request);
                    } catch (Exception e2) {
                        ex = e2;
                    }
                }
                lastError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                logger.debug("carrot dubbo listInstances failed on {}: {}", node, lastError);
            }
        }
        logger.warn("carrot dubbo listInstances failed on all nodes: {}", lastError);
        return Discovery.ListInstancesResponse.newBuilder()
                .setCode(EResultCode.FAILED.getCode())
                .setMessage(lastError)
                .setVersion(0)
                .build();
    }

    StreamObserver<Discovery.HeartbeatRequest> openHeartbeatStream(StreamObserver<Discovery.Reply> responseObserver) {
        return openHeartbeatStream(currentNode, responseObserver);
    }

    /**
     * 在注册成功的那条 channel 上打开心跳流，避免心跳被其它服务的节点切换打断。
     */
    StreamObserver<Discovery.HeartbeatRequest> openHeartbeatStream(HostPort node,
            StreamObserver<Discovery.Reply> responseObserver) {
        return asyncStub(requireNode(node)).heartbeatStream(responseObserver);
    }

    List<HostPort> refreshServerNodes() {
        List<HostPort> seeds = parseSeedNodes(registryUrl);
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
                            logger.debug("carrot dubbo ignore unusable server node: {}", candidate);
                            continue;
                        }
                        merged.add(candidate);
                    }
                    break;
                }
            } catch (Exception e) {
                logger.debug("carrot dubbo getServerList failed on {}: {}", seed, e.getMessage());
            }
        }
        this.knownServerNodes = Collections.unmodifiableList(sanitize(merged));
        return knownServerNodes;
    }

    /**
     * 待尝试的节点列表：优先 {@code preferred}，其余随机打散，保证单个节点挂掉还能启动。
     */
    List<HostPort> candidateNodes(HostPort preferred) {
        List<HostPort> nodes = knownServerNodes;
        if (nodes == null || nodes.isEmpty() || nodes.size() == 1) {
            try {
                nodes = refreshServerNodes();
            } catch (Exception e) {
                logger.debug("carrot dubbo refresh server nodes failed: {}", e.getMessage());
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

    HostPort switchToRandomServerNode() {
        List<HostPort> nodes = nodesOrSeeds();
        HostPort selected = nodes.get(ThreadLocalRandom.current().nextInt(nodes.size()));
        currentNode = selected;
        return selected;
    }

    HostPort switchToNextRandomServerNode(HostPort excluded) {
        List<HostPort> nodes = nodesOrSeeds();
        if (nodes.size() == 1) {
            currentNode = nodes.get(0);
            return nodes.get(0);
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

    HostPort getCurrentNode() {
        return currentNode;
    }

    void setCurrentNode(HostPort node) {
        if (node != null) {
            this.currentNode = node;
        }
    }

    /**
     * 关闭全部 channel（只有 {@link #destroy()} 场景才用，业务失败不要调）。
     */
    void closeChannel() {
        synchronized (channelLock) {
            for (Map.Entry<HostPort, NodeChannel> entry : channels.entrySet()) {
                entry.getValue().close();
            }
            channels.clear();
        }
    }

    void destroy() {
        closeChannel();
    }

    private List<HostPort> nodesOrSeeds() {
        List<HostPort> nodes = knownServerNodes;
        if (nodes == null || nodes.isEmpty()) {
            nodes = sanitize(parseSeedNodes(registryUrl));
            knownServerNodes = nodes;
        }
        return nodes;
    }

    private HostPort requireNode(HostPort node) {
        if (node != null) {
            return node;
        }
        HostPort fallback = currentNode;
        if (fallback == null) {
            List<HostPort> nodes = nodesOrSeeds();
            if (nodes.isEmpty()) {
                throw new IllegalStateException("No carrot server node available");
            }
            fallback = nodes.get(0);
            currentNode = fallback;
        }
        return fallback;
    }

    private DiscoveryServiceGrpc.DiscoveryServiceBlockingStub blockingStub(HostPort node) {
        return channel(node).blockingStub;
    }

    private DiscoveryServiceGrpc.DiscoveryServiceStub asyncStub(HostPort node) {
        return channel(node).asyncStub;
    }

    private NodeChannel channel(HostPort node) {
        NegotiationType want = negotiationType;
        NodeChannel existing = channels.get(node);
        if (existing != null && existing.isUsable() && existing.negotiationType == want) {
            return existing;
        }
        synchronized (channelLock) {
            existing = channels.get(node);
            if (existing != null && existing.isUsable() && existing.negotiationType == want) {
                return existing;
            }
            if (existing != null) {
                existing.close();
            }
            NodeChannel created = new NodeChannel(node, want);
            channels.put(node, created);
            return created;
        }
    }


    private boolean maybeSwitchToPlaintextUpgrade(Exception e) {
        if (negotiationType != NegotiationType.PLAINTEXT) {
            return false;
        }
        String message = e == null ? null : e.getMessage();
        if (message == null || !message.contains("unexpected EOS")) {
            return false;
        }
        // 只改协商方式，channel 在下次 channel(node) 时按新方式重建
        negotiationType = NegotiationType.PLAINTEXT_UPGRADE;
        return true;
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
            // 全都不可用时退回原始列表，避免把自己搞成"无节点可用"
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

    private static Discovery.Reply failedReply(String message) {
        return Discovery.Reply.newBuilder()
                .setCode(EResultCode.FAILED.getCode())
                .setMessage(message)
                .build();
    }

    private static List<HostPort> parseSeedNodes(URL url) {
        List<HostPort> nodes = new ArrayList<>();
        if (url.getHost() != null && !url.getHost().isBlank() && url.getPort() > 0) {
            nodes.add(new HostPort(url.getHost(), url.getPort()));
        }
        String backup = url.getParameter("backup", "");
        if (!backup.isBlank()) {
            for (String item : backup.split(",")) {
                if (item == null || item.isBlank()) {
                    continue;
                }
                nodes.add(HostPort.parse(item.trim()));
            }
        }
        return dedup(nodes);
    }

    private static List<HostPort> dedup(List<HostPort> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        List<HostPort> out = new ArrayList<>();
        for (HostPort node : nodes) {
            if (node == null) {
                continue;
            }
            if (!out.contains(node)) {
                out.add(node);
            }
        }
        return out;
    }

    private static final class NodeChannel {
        private final ManagedChannel channel;
        private final DiscoveryServiceGrpc.DiscoveryServiceBlockingStub blockingStub;
        private final DiscoveryServiceGrpc.DiscoveryServiceStub asyncStub;
        private final NegotiationType negotiationType;

        private NodeChannel(HostPort node, NegotiationType negotiationType) {
            this.negotiationType = negotiationType;
            this.channel = NettyChannelBuilder.forAddress(node.host(), node.port())
                    .negotiationType(negotiationType)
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
                } catch (Exception e) {
                    logger.debug("carrot dubbo close channel failed: {}", e.getMessage());
                }
            }
        }
    }

    record HostPort(String host, int port) {
        static HostPort parse(String address) {
            int index = address.lastIndexOf(':');
            if (index <= 0 || index >= address.length() - 1) {
                throw new IllegalArgumentException("Invalid host:port value: " + address);
            }
            String host = address.substring(0, index).trim();
            int port = Integer.parseInt(address.substring(index + 1).trim());
            if (host.isBlank() || port <= 0 || port > 65535) {
                throw new IllegalArgumentException("Invalid host:port value: " + address);
            }
            return new HostPort(host, port);
        }
    }
}
