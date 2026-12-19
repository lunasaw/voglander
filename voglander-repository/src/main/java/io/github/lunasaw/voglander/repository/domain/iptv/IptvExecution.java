package io.github.lunasaw.voglander.repository.domain.iptv;

public record IptvExecution(String taskId, String executionId, int attempt, String syncType) {}
