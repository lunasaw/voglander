package io.github.lunasaw.voglander.web.api.cascade;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.sipgateway.core.api.CommandHandler;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayCommand;
import io.github.lunasaw.sipgateway.core.core.CommandHandlerRegistry;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.*;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.CascadePeerOfferManager;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.cascade.CascadePeerOfferStore;
import io.github.lunasaw.voglander.service.cascade.ManagedCascadeExchange;
import io.github.lunasaw.voglander.service.sse.*;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.internal.InternalCommandController;
import io.github.lunasaw.voglander.web.api.sse.controller.SseController;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.filter.InternalAuthFilter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpMethod;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

class InternalProtocolContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JsonNode steps;
    private final X509Certificate cert = mock(X509Certificate.class);
    private final String pin;

    InternalProtocolContractTest() throws Exception {
        Path file = Path.of("scripts/backend-regression/internal-287.json");
        if (!Files.exists(file)) file = Path.of("..").resolve(file);
        var bytes = Files.readAllBytes(file);
        assertEquals("f0ff288142243b8ec4029991155f751a624e1d58d2e0086cf8450cac0cd1eca0", hash(bytes));
        steps = JSON.readTree(bytes).required("steps");
        when(cert.getEncoded()).thenReturn(new byte[] {8, 9, 10});
        pin = hash(cert.getEncoded());
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static MockMvc mvc(Object target, jakarta.servlet.Filter... filters) {
        var factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(new ControllerExceptionLogAspect());
        Object proxy = factory.getProxy();
        return MockMvcBuilders.standaloneSetup(proxy).setControllerAdvice(new GlobalExceptionHandler())
            .addFilters(filters).build();
    }

    private static MockHttpServletRequestBuilder input(JsonNode step) {
        var builder = request(HttpMethod.valueOf(step.required("method").asText().toUpperCase(Locale.ROOT)),
            step.required("path").asText());
        if (step.has("accept")) builder.accept(step.required("accept").asText());
        if (step.has("body")) builder.contentType("application/json").content(step.required("body").asText());
        return builder;
    }

    private static void check(JsonNode step, MvcResult result) throws Exception {
        var response = result.getResponse();
        assertEquals(step.required("http").intValue(), response.getStatus(), "Apifox " + step.required("id"));
        if (step.has("field")) {
            JsonNode body = JSON.readTree(response.getContentAsByteArray());
            assertEquals(step.required("value"), body.required(step.get("field").asText()));
            if (step.has("message")) assertEquals(step.required("message"), body.required("msg"));
        }
    }

    @Test
    void sipDispatchIsAuthenticatedAndOccursExactlyOnce() throws Exception {
        var controller = new InternalCommandController();
        var registry = mock(CommandHandlerRegistry.class);
        var handler = mock(CommandHandler.class);
        when(registry.require(anyString())).thenReturn(handler);
        ReflectionTestUtils.setField(controller, "commandHandlerRegistry", registry);
        var filter = new InternalAuthFilter();
        String secret = UUID.randomUUID().toString();
        ReflectionTestUtils.setField(filter, "secret", secret);
        ReflectionTestUtils.setField(filter, "allowedIpsRaw", "127.0.0.1");
        MockMvc http = mvc(controller, filter);
        for (int i = 1; i <= 6; i++) {
            var step = steps.required("9186981-" + i);
            var req = input(step);
            if (i == 1) req.with(r -> { r.setRemoteAddr("192.0.2.1"); return r; });
            if (i >= 3) {
                String ts = Long.toString(System.currentTimeMillis() - (i == 3 ? 120000 : 0));
                String signature = ReflectionTestUtils.invokeMethod(InternalAuthFilter.class,
                    "hmacSha256", secret, "relay:" + ts);
                req.header("X-Node-Id", "relay").header("X-Internal-Ts", ts)
                    .header("X-Internal-Sig", i == 5 ? signature : "invalid");
            }
            var result = http.perform(req).andReturn();
            check(step, result);
            if (i < 5) verifyNoInteractions(registry, handler);
            if (i == 5) {
                assertEquals(0, result.getResponse().getContentAsByteArray().length);
                JsonNode command = JSON.readTree(step.get("body").asText());
                var actual = ArgumentCaptor.forClass(GatewayCommand.class);
                verify(registry).require(command.get("type").asText());
                verify(handler).handle(actual.capture());
                assertEquals(command.get("type").asText(), actual.getValue().type());
                assertEquals(command.get("deviceId").asText(), actual.getValue().deviceId());
                assertEquals(command.get("payload"), JSON.valueToTree(actual.getValue().payload()));
            }
        }
        verifyNoMoreInteractions(registry, handler);
    }

    private static UserDTO member(long id, String... grants) {
        UserDTO user = new UserDTO();
        user.setId(id);
        user.setPermissions(List.of(grants));
        return user;
    }

    @Test
    void anonymousSubscriptionIsRejectedBeforeRegistration() throws Exception {
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("qaMemberToken")).thenReturn(member(2));
        var bus = mock(SseEventBus.class);
        var http = mvc(new SseController(bus, new AuthenticatedUserResolver(auth)));
        var checks = new ArrayList<org.junit.jupiter.api.function.Executable>();
        var submittedTokens = new ArrayList<String>();
        for (int i : List.of(1, 5, 6, 7)) {
            var step = steps.required("9186990-" + i);
            checks.add(() -> {
                var result = http.perform(input(step)).andReturn();
                String token = result.getRequest().getParameter("token");
                if (token != null && !token.isBlank()) submittedTokens.add(token);
                verifyNoInteractions(bus);
                assertFalse(result.getRequest().isAsyncStarted());
                check(step, result);
                var response = result.getResponse();
                assertEquals(step.required("contentType").asText(), response.getContentType());
                assertEquals(2, JSON.readTree(response.getContentAsByteArray()).size(), "only code and msg");
            });
        }
        assertAll(checks);
        assertEquals(1, submittedTokens.size());
        verify(auth, only()).getUserByToken(submittedTokens.get(0));
    }

    @Test
    void eventDeliveryPreservesOrderAndDisconnectReleasesSubscriber() throws Exception {
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("qaToken")).thenReturn(member(1, "Media:Onvif:List"));
        when(auth.getUserByToken("qaMemberToken")).thenReturn(member(2));
        var policy = spy(new SseDeliveryAuthorizer());
        var bus = new LocalSseEventBus(policy);
        var http = mvc(new SseController(bus, new AuthenticatedUserResolver(auth)));
        for (int i = 3; i <= 4; i++) {
            var step = steps.required("9186990-" + i);
            var result = http.perform(input(step)).andReturn();
            check(step, result);
            assertTrue(result.getRequest().isAsyncStarted());
            String topic = i == 3 ? "onviflab.trace" : "device";
            var first = new SseEvent(topic, Map.of("actorId", "1", "sequence", 101));
            var second = new SseEvent(topic, Map.of("actorId", "1", "sequence", 102));
            bus.publish(new SseEvent(i == 3 ? topic : "other", Map.of("actorId", "stranger")));
            assertEquals(0, result.getResponse().getContentAsByteArray().length);
            bus.publish(first);
            bus.publish(second);
            var subscription = ArgumentCaptor.forClass(SseSubscriptionContext.class);
            verify(policy).allow(subscription.capture(), same(first));
            assertEquals(i == 3 ? "1" : "2", subscription.getValue().getUserId());
            assertEquals(i == 3 ? Set.of(topic) : Set.of(topic, "live"), subscription.getValue().getTopics());
            var response = result.getResponse();
            assertTrue(response.getContentType().startsWith("text/event-stream"));
            String stream = response.getContentAsString();
            assertTrue(stream.contains("event:" + topic));
            assertTrue(stream.indexOf("\"sequence\":101") >= 0 && stream.indexOf("\"sequence\":102") > stream.indexOf("\"sequence\":101"));
            result.getRequest().getAsyncContext().complete();
            clearInvocations(policy);
            bus.publish(first);
            verifyNoInteractions(policy);
        }
    }

    private MockHttpServletRequestBuilder peerStep(int i) {
        var req = input(steps.required("9186980-" + i));
        if (i != 2 && i != 15) req.secure(true).requestAttr("jakarta.servlet.request.X509Certificate",
            new X509Certificate[] {cert});
        return req;
    }

    @Test
    void registrationIsIdempotentAndReadableByTheOwner() throws Exception {
        verifyRegistration(List.of(1, 4, 5, 8));
    }

    private ManagedSettings settings(boolean upper, ManagedCascadeManager.Pair pair) {
        var local = upper ? pair.upper() : pair.lower();
        var env = new MockEnvironment();
        String peer = "voglander.cascade.managed-peer.";
        env.setProperty(peer + "local-site", local.site());
        env.setProperty(peer + "peer-site", local.peer());
        env.setProperty(peer + "local-role", local.role());
        env.setProperty(peer + "peer-cert-sha256", pin);
        env.setProperty(peer + "enabled", "true");
        env.setProperty(ManagedProtocol.PREFIX + "platform-id", pair.invite().platformId());
        env.setProperty(ManagedProtocol.PREFIX + "device-id", pair.invite().channel());
        env.setProperty(ManagedProtocol.PREFIX + "node-id", local.node());
        env.setProperty(ManagedProtocol.PREFIX + "channels", pair.invite().channel());
        return new ManagedSettings(env);
    }

    @Test
    void mediaNegotiationChecksReplayAndReadbackAcrossPeers() throws Exception {
        var baseline = JSON.readValue(steps.required("9186980-13").get("body").asText(), ManagedPeer.Query.class);
        var pair = baseline.pair();
        var upper = settings(true, pair);
        var lower = settings(false, pair);
        UUID id = pair.lower().attempt();
        var offers = mock(CascadePeerOfferManager.class);
        when(offers.registered(CascadePeerOfferManager.Peer.forLocalRole(lower.site, lower.peer, lower.role), id))
            .thenReturn(true);
        var node = mock(ManagedNode.class);
        when(node.generation()).thenReturn(pair.lower().generation());
        when(node.proof(any())).thenReturn(ManagedProtocol.PRESENT);
        var store = mock(ManagedCascadeManager.class);
        var stored = new java.util.concurrent.atomic.AtomicReference<ManagedCascadeManager.Pair>();
        doAnswer(call -> {
            if (!stored.compareAndSet(null, call.getArgument(0))) throw new IllegalStateException("unavailable");
            return null;
        }).when(store).prepare(any());
        when(store.find(id, "UPPER")).thenAnswer(call -> Optional.of(
            new ManagedCascadeManager.Entry(stored.get(), upper.device, "MUTATION_POSSIBLE", 7L)));
        var south = mvc(new ManagedMediaController(lower, new ManagedCascadeExchange(lower, node, store, offers)));
        var north = mvc(new ManagedMediaController(upper, new ManagedCascadeExchange(upper, node, store, offers)));
        // Only the clock and the two random owner epochs vary between runs.
        long time = System.currentTimeMillis();
        for (int i = 11; i <= 17; i++) {
            var step = steps.required("9186980-" + i);
            String body = step.get("body").asText().replace(Long.toString(baseline.issuedMs()), Long.toString(time))
                .replace(pair.upper().owner().toString(), upper.owner.toString())
                .replace(pair.lower().owner().toString(), lower.owner.toString());
            var result = (i == 14 ? north : south).perform(peerStep(i).content(body)).andReturn();
            check(step, result);
            var response = result.getResponse();
            assertEquals("no-store", response.getHeader("Cache-Control"));
            if (response.getStatus() == 200) {
                var answer = JSON.readTree(response.getContentAsByteArray());
                var request = JSON.readTree(body);
                assertEquals(request.get("nonce"), answer.get("nonce"));
                assertEquals(request.get("sender"), answer.get("audience"));
                assertEquals(request.get("audience"), answer.get("sender"));
                if (i == 11) assertEquals(id.toString(), answer.required("identity").required("attempt").asText());
                if (i == 13) assertEquals(request.get("pair"), JSON.valueToTree(stored.get()));
                if (i == 14) assertEquals(7, answer.required("revision").intValue());
            } else {
                assertEquals(0, response.getContentAsByteArray().length);
            }
        }
        verify(store, times(2)).prepare(eq(stored.get()));
        verify(node).proof(eq(stored.get().upper()));
    }

    /** #495. Reproduce with the controller aspect and global exception mapping present. */
    @Test
    void subscriptionRejectsMissingRoleBeforeRegistration() throws Exception {
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("qaMemberToken")).thenReturn(member(2));
        var bus = mock(SseEventBus.class);
        var http = mvc(new SseController(bus, new AuthenticatedUserResolver(auth)));
        for (int i = 1; i <= 2; i++) {
            var step = steps.required("9186990-" + i);
            var result = http.perform(input(step)).andReturn();
            verifyNoInteractions(bus);
            check(step, result);
        }
        var denied = steps.required("9186990-2");
        var eventSource = http.perform(input(denied).accept("text/event-stream")).andReturn();
        check(denied, eventSource);
        assertTrue(eventSource.getResponse().getContentType().startsWith("application/json"));
        verifyNoInteractions(bus);
    }

    /** #496. Run the entire sequence including readbacks even if one HTTP assertion fails. */
    @Test
    void registrationIsIdempotentAndSurvivesRejectedWrites() throws Exception {
        verifyRegistration(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 18, 19));
    }

    private void verifyRegistration(List<Integer> sequence) throws Exception {
        var rows = new HashMap<UUID, UUID>();
        var store = mock(CascadePeerOfferStore.class);
        var offers = new CascadePeerOfferManager(store);
        var http = mvc(new ManagedCascadeAttemptController(offers, "south", "north", "LOWER", pin));
        doAnswer(call -> {
            if (rows.putIfAbsent(call.getArgument(0), call.getArgument(4)) != null) throw new DuplicateKeyException("id");
            return null;
        }).when(store).insert(any(), eq("south"), eq("north"), eq("UPPER"), any());
        when(store.owner(any(), eq("south"), eq("north"), eq("UPPER")))
            .thenAnswer(call -> Optional.ofNullable(rows.get(call.getArgument(0))));
        var checks = new java.util.ArrayList<org.junit.jupiter.api.function.Executable>();
        for (int i : sequence) {
            if (i == 9 || i == 18) {
                RuntimeException failure = i == 9 ? new DataAccessResourceFailureException("simulated outage")
                    : new IllegalStateException("simulated unexpected fault");
                doThrow(failure)
                    .doAnswer(call -> Optional.ofNullable(rows.get(call.getArgument(0))))
                    .when(store).owner(any(), anyString(), anyString(), anyString());
            }
            var result = http.perform(peerStep(i)).andReturn();
            var step = steps.required("9186980-" + i);
            checks.add(() -> check(step, result));
            checks.add(() -> assertEquals("no-store", result.getResponse().getHeader("Cache-Control")));
            int size = rows.size();
            int expected = i < 4 ? 0 : 1;
            checks.add(() -> assertEquals(expected, size));
        }
        checks.add(() -> assertEquals(Set.of(UUID.fromString(JSON.readTree(steps.get("9186980-4").get("body").asText())
            .get("peerOwnerEpoch").asText())), new HashSet<>(rows.values())));
        assertAll(checks);
    }
}
