package io.github.lunasaw.voglander.service.stream;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Immutable allow-list shared by the HTTP classifier and the asynchronous consumer. */
@ConfigurationProperties(prefix = "voglander.zlm.flow-report")
public final class ZlmFlowProperties {
    public static final int MAX_SERVER_ID = 64; // tb_media_node.server_id
    private static final int MAX_NODES = 64;
    private static final Pattern SAFE_ALIAS = Pattern.compile("[a-z][a-z0-9_-]{0,31}");
    private final Map<String, String> aliases;
    private final Map<String, String> serverIds;

    public record Node(String serverId, String alias) {}

    public ZlmFlowProperties(List<Node> nodes) {
        // Never accept a partial or ambiguous list. Invalid statistics settings must not block hooks.
        var valid = validNodes(nodes) ? nodes : List.<Node>of();
        aliases = valid.stream().collect(Collectors.toUnmodifiableMap(Node::serverId, Node::alias));
        serverIds = valid.stream().collect(Collectors.toUnmodifiableMap(Node::alias, Node::serverId));
    }

    private static boolean validNodes(List<Node> nodes) {
        if (nodes == null || nodes.isEmpty() || nodes.size() > MAX_NODES) return false;
        var names = new HashSet<String>();
        for (Node node : nodes) {
            if (node == null || node.serverId() == null || node.serverId().isBlank()
                || node.serverId().length() > MAX_SERVER_ID || node.alias() == null
                || !SAFE_ALIAS.matcher(node.alias()).matches()
                || !names.add(node.serverId()) || !names.add(node.alias())) {
                return false;
            }
        }
        return true;
    }

    public boolean configured() {
        return !aliases.isEmpty();
    }

    public String aliasFor(String serverId) {
        return aliases.get(serverId);
    }

    String serverIdFor(String alias) {
        return serverIds.get(alias);
    }
}
