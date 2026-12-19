package io.github.lunasaw.voglander.manager.domaon.dto.iptv;

import java.time.LocalDateTime;
import java.util.List;

public final class IptvCatalog {
    private IptvCatalog() {}

    public enum Dimension {
        CATEGORY("categories"), LANGUAGE("languages"), COUNTRY("countries");

        private final String endpoint;

        Dimension(String endpoint) {
            this.endpoint = endpoint;
        }

        public String endpoint() {
            return endpoint;
        }
    }

    public record Entry(Long id, String code, String name) {}

    public record Channel(Long id, String channelId, String name, String logo, String countryCode,
                          List<String> categoryIds, List<String> languageCodes,
                          LocalDateTime createTime, LocalDateTime updateTime) {
        public static Channel input(String channelId, String name, String logo, String countryCode,
                                    List<String> categoryIds, List<String> languageCodes) {
            return new Channel(null, channelId, name, logo, countryCode, categoryIds, languageCodes, null, null);
        }
    }

    public record Query(String name, String category, List<String> countries, List<String> languages) {}

    public record Listing<T>(long total, List<T> items) {
        public static long offset(int page, int size) {
            if (page < 1 || size < 1 || size > 1000) {
                throw new IllegalArgumentException("参数错误");
            }
            return Math.multiplyExact(page - 1L, size);
        }
    }

    public record Totals(long channelCount, long categoryCount, long languageCount, long countryCount) {}

    public record Distribution(String code, String name, long channelCount) {}
}
