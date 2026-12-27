package io.munex.miner.net;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.munex.miner.util.AnsiLog;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Discovers online Munex nodes from the registry endpoint with automatic fallback to seed nodes.
 */
public final class NodeDiscovery {

    public static final String DEFAULT_REGISTRY_URL = "https://munex-registry.munex.workers.dev/nodes";
    public static final String SEED_NODE_CUSTOM = "ws://munex.smchuzza.tech:8080/ws";
    public static final String SEED_NODE_PRIMARY = "ws://62.83.173.198:8080/ws";
    public static final String SEED_NODE_SECONDARY = "ws://munexseed1.duckdns.org:8080/ws";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private NodeDiscovery() {}

    public static List<String> discover(String explicitNodeUrl, String registryUrl) {
        if (explicitNodeUrl != null && !explicitNodeUrl.isBlank()) {
            List<String> custom = new ArrayList<>();
            for (String part : explicitNodeUrl.split(",")) {
                String s = part.trim();
                if (!s.isBlank()) {
                    if (!s.startsWith("ws://") && !s.startsWith("wss://")) {
                        s = "ws://" + s + (s.contains(":") ? "" : ":8080") + "/ws";
                    }
                    custom.add(s);
                }
            }
            if (!custom.isEmpty()) {
                return custom;
            }
        }
        Set<String> nodes = new LinkedHashSet<>();
        nodes.add(SEED_NODE_CUSTOM);
        String reg = (registryUrl == null || registryUrl.isBlank()) ? DEFAULT_REGISTRY_URL : registryUrl.trim();
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(reg))
                        .timeout(Duration.ofSeconds(15))
                        .GET()
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    JsonNode root = MAPPER.readTree(resp.body());
                    JsonNode arr = root.get("nodes");
                    if (arr != null && arr.isArray()) {
                        for (JsonNode n : arr) {
                            String wsUrl = n.path("ws_url").asText("");
                            if (!wsUrl.isBlank()) {
                                nodes.add(wsUrl);
                            } else {
                                String ip = n.path("ip").asText("");
                                int port = n.path("ws_port").asInt(0);
                                if (!ip.isBlank() && port > 0) {
                                    nodes.add("ws://" + ip + ":" + port + "/ws");
                                }
                            }
                        }
                    }
                    if (!nodes.isEmpty()) {
                        AnsiLog.info("registry returned %d node(s)", nodes.size());
                        break;
                    }
                } else {
                    AnsiLog.warn("registry HTTP %d (attempt %d/2)", resp.statusCode(), attempt);
                }
            } catch (Exception e) {
                AnsiLog.warn("registry fetch failed (attempt %d/2): %s", attempt, e.getMessage());
            }
        }
        nodes.add(SEED_NODE_PRIMARY);
        nodes.add(SEED_NODE_SECONDARY);
        return new ArrayList<>(nodes);
    }
}
