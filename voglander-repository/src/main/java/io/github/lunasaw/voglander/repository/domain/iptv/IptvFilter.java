package io.github.lunasaw.voglander.repository.domain.iptv;

import java.util.List;

public record IptvFilter(String name, String category, List<String> countries, List<String> languages,
                         List<String> languageAliases) {}
