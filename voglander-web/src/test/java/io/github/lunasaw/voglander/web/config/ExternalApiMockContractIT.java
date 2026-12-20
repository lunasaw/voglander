package io.github.lunasaw.voglander.web.config;

/**
 * Independent replay of #287 with the byte-pinned private v4 export and all original scripts.
 * Set VOG_APIFOX_CONTRACT, VOG_APIFOX_SHA256, NODE_PATH (runner/node_modules) and java.io.tmpdir=/tmp.
 */
final class ExternalApiMockContractIT extends ExternalApiMockContractTest {
    @Override
    boolean verifyExport() { return true; }
}
