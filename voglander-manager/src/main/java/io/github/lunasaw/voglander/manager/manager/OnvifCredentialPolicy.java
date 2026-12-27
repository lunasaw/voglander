package io.github.lunasaw.voglander.manager.manager;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Pure rule selection. Only a locally confirmed manufacturer is eligible for matching. */
public final class OnvifCredentialPolicy {
    private OnvifCredentialPolicy() {}

    public record Range(long base, long mask, int prefix) {
        public static Range parse(String cidr) {
            String[] parts = cidr.strip().split("/", -1);
            if (parts.length != 2 || !parts[1].matches("[0-9]{1,2}")) throw new IllegalArgumentException("IPv4 CIDR");
            int prefix = Integer.parseInt(parts[1]);
            if (prefix < 8 || prefix > 32) throw new IllegalArgumentException("IPv4 prefix");
            long mask = (0xffffffffL << (32 - prefix)) & 0xffffffffL;
            long base = address(parts[0]);
            if ((base & mask) != base) throw new IllegalArgumentException("Use a network address");
            return new Range(base, mask, prefix);
        }

        public boolean contains(String host) { return (address(host) & mask) == base; }
        boolean covers(Range child) { return prefix <= child.prefix && (child.base & mask) == base; }
    }

    public record Rule(String id, Range range, String manufacturer) {
        int rank(String host, String verifiedVendor) {
            if (range != null && !range.contains(host)) return -1;
            if (!manufacturer.isEmpty() && !manufacturer.equals(verifiedVendor)) return -1;
            return (manufacturer.isEmpty() ? 0 : 64) + (range == null ? 0 : range.prefix);
        }
    }

    public static Optional<Rule> select(List<Rule> rules, String host, String verifiedVendor) {
        Rule winner = null;
        int rank = -1;
        boolean ambiguous = false;
        for (var rule : rules) {
            int current = rule.rank(host, vendor(verifiedVendor));
            if (current < 0) continue;
            if (current > rank) {
                rank = current;
                winner = rule;
                ambiguous = false;
            } else if (current == rank) {
                ambiguous = true;
            }
        }
        return ambiguous ? Optional.empty() : Optional.ofNullable(winner);
    }

    public static String vendor(String name) { return name == null ? "" : name.strip().toLowerCase(Locale.ROOT); }

    static long address(String host) {
        if (host == null || !host.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}")) throw new IllegalArgumentException("IPv4 address");
        long ip = 0;
        for (String octet : host.split("\\.")) {
            int value = Integer.parseInt(octet);
            if (value > 255) throw new IllegalArgumentException("IPv4 octet");
            ip = (ip << 8) | value;
        }
        return ip;
    }
}
