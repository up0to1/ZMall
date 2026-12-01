package com.hmall.user.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.user.authority.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MallworkAuthControllerTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"login","refresh","verify","revoke"})
    void noInternalActionAcceptsAnUnsignedWebIdentity(String action) throws Exception {
        SourceAuthProperties properties=new SourceAuthProperties();
        MallworkAuthService service=mock(MallworkAuthService.class);
        SourceAuthAuthenticator authenticator=new SourceAuthAuthenticator(properties,(client,nonce,expiry)->true);
        MockMvc mvc=MockMvcBuilders.standaloneSetup(new MallworkAuthController(authenticator,service,new ObjectMapper())).build();
        mvc.perform(post("/users/internal/mallwork-auth/"+action).header("user-info","3").header("authorization","fixture-web-jwt")
                .contentType("application/json").content("{}")) .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }
    @Test void signedLoginUsesExactBodyAndRejectsReplayedNonce() throws Exception {
        SourceAuthProperties properties = new SourceAuthProperties();
        String secret = "0123456789abcdef0123456789abcdef";
        properties.setClientSecrets(Map.of("mallwork", secret));
        Set<String> nonces = new HashSet<>();
        SourceAuthAuthenticator authenticator = new SourceAuthAuthenticator(properties,
                (client, nonce, expires) -> nonces.add(client + nonce));
        MallworkAuthService service = mock(MallworkAuthService.class);
        when(service.login("mallwork", "fixture", "password", true, "browser"))
                .thenReturn(Map.of("session_id", "fixture-session"));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new MallworkAuthController(authenticator, service, new ObjectMapper())).build();
        String path = "/users/internal/mallwork-auth/login";
        String body = "{\"username\":\"fixture\",\"password\":\"password\",\"remember_me\":true,\"device_label\":\"browser\"}";
        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = "fixture-nonce-000001";
        String signature = SourceAuthSignature.sign("mallwork", "POST", path, timestamp, nonce,
                body.getBytes(StandardCharsets.UTF_8), secret);
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post(path).contentType("application/json").content(body)
                    .header("X-Source-Client-Id", "mallwork").header("X-Source-Timestamp", timestamp)
                    .header("X-Source-Nonce", nonce).header("X-Source-Signature", signature))
                    .andExpect(status().is(attempt == 0 ? 200 : 401));
        }
        verify(service, times(1)).login("mallwork", "fixture", "password", true, "browser");
        mvc.perform(post(path).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
    }
}
