package io.github.lunasaw.voglander.service.image;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;

import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.AdministrativeRegion;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** A comparison with an independently approved manifest, never a grant to distribute the data. */
@Component
@ConditionalOnProperty(name = "voglander.administrative-regions.enabled", havingValue = "true")
public class AdministrativeRegionCoverage {
    // Provincial roots from offline-seed-v1. District completeness comes from the reviewed hierarchy.
    private static final Set<String> ROOTS = Set.of("110000", "120000", "130000", "140000", "150000",
        "210000", "220000", "230000", "310000", "320000", "330000", "340000", "350000", "360000",
        "370000", "410000", "420000", "430000", "440000", "450000", "460000", "500000", "510000",
        "520000", "530000", "540000", "610000", "620000", "630000", "640000", "650000", "710000",
        "810000", "820000");
    private static final Set<String> ROOT_ONLY_ALLOWED = Set.of("710000", "810000", "820000");

    public record Report(String regionVersion, String catalogIdentity, String review, String sourceSha256,
                         String hierarchySha256, int provinces, int cities, int districts,
                         List<String> missingProvinceCodes, List<String> mainlandWithoutDistricts) {}

    private final Report report;

    public AdministrativeRegionCoverage(TianyanRegionCatalog catalog,
        @Value("${voglander.tianyan.region-catalog-reviewed-source:}") String reviewedSource,
        @Value("${voglander.administrative-regions.expected-version:}") String version,
        @Value("${voglander.administrative-regions.expected-source-sha256:}") String sourceHash,
        @Value("${voglander.administrative-regions.expected-catalog-sha256:}") String catalogHash,
        @Value("${voglander.administrative-regions.expected-hierarchy-sha256:}") String hierarchyHash) {
        // The provider fixes both the loaded bytes and provenance at startup. Never reopen its path.
        var rows = new TreeMap<String, AdministrativeRegion>();
        var roots = new HashSet<String>();
        var uncovered = new HashSet<String>();
        for (var province : catalog.administrativeChildren(null)) {
            roots.add(province.code());
            rows.put(province.code(), province);
            boolean district = false;
            for (var child : catalog.administrativeChildren(province.code())) {
                rows.put(child.code(), child);
                if ("DISTRICT".equals(child.level())) {
                    district = true; // Municipalities and direct-administered counties.
                } else {
                    for (var county : catalog.administrativeChildren(child.code())) {
                        rows.put(county.code(), county);
                        district = true;
                    }
                }
            }
            if (!district && ROOTS.contains(province.code()) && !ROOT_ONLY_ALLOWED.contains(province.code())) {
                uncovered.add(province.code());
            }
        }
        StringBuilder manifest = new StringBuilder();
        int cities = 0;
        for (var row : rows.values()) {
            if ("CITY".equals(row.level())) cities++;
            manifest.append(row.code()).append('\t').append(row.parentCode() == null ? "" : row.parentCode())
                .append('\t').append(row.level()).append('\n');
        }
        String hierarchy = sha256(manifest.toString());
        String identity = catalog.bindingIdentity();
        String source = "";
        String status;
        if (identity.startsWith("BUILT_IN:")) {
            status = "BUILT_IN";
        } else if (!identity.startsWith("SITE_EVIDENCE_BOUND:") || reviewedSource.isBlank()) {
            status = "UNREVIEWED";
        } else {
            source = sha256(reviewedSource);
            if (version.isBlank() || sourceHash.isBlank() || catalogHash.isBlank() || hierarchyHash.isBlank()) {
                status = "NOT_PINNED";
            } else {
                boolean matches = ROOTS.equals(roots) && uncovered.isEmpty() && version.equals(catalog.version())
                    && identity.equals("SITE_EVIDENCE_BOUND:" + version + ":" + catalogHash)
                    && source.equals(sourceHash) && hierarchy.equals(hierarchyHash);
                status = matches ? "MATCHED" : "MISMATCH";
            }
        }
        report = new Report(catalog.version(), identity, status, source, hierarchy, roots.size(), cities,
            rows.size() - roots.size() - cities, ROOTS.stream().filter(code -> !roots.contains(code)).sorted().toList(),
            uncovered.stream().sorted().toList());
    }

    public Report report() {
        return report;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }
}
