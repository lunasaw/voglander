package io.github.lunasaw.voglander.web.config;

/** Checks all original v4 assertions using the same private input as ExternalApiMockContractIT. */
final class ProxyMockContractIT extends ProxyMockContractTest {
    @Override
    boolean verifyExport() { return true; }
}
