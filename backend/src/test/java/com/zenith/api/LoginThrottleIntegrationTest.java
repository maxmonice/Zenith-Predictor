package com.zenith.api;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zenith.security.AppUser;
import com.zenith.security.AppUserRepository;
import com.zenith.security.SecurityConfig;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Throttle through the real security filter chain. The property override gives this class its own Spring context
 * (and its own throttle instance), so state cannot leak into other test classes; no @DirtiesContext needed.
 */
@WebMvcTest(AuthController.class)
@Import(SecurityConfig.class)
@org.springframework.test.context.TestPropertySource(properties = "zenith.security.login-throttle.max-failures=3")
class LoginThrottleIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired PasswordEncoder encoder;
    @MockitoBean AppUserRepository users;

    @BeforeEach
    void user() {
        when(users.findByUsername(anyString())).thenReturn(Optional.empty());
        for (String u : new String[] {"thr-alice", "thr-bob", "thr-carol"}) {
            when(users.findByUsername(u)).thenReturn(Optional.of(new AppUser(u, encoder.encode("right-pass-1"))));
        }
    }

    private MockHttpServletRequestBuilder login(String user, String pass) {
        return post("/api/auth/login").with(csrf()).param("username", user).param("password", pass);
    }

    @Test
    void locksAfterMaxFailuresEvenForCorrectPasswordAndOtherUsersUnaffected() throws Exception {
        for (int i = 0; i < 3; i++) mvc.perform(login("thr-alice", "wrong")).andExpect(status().isUnauthorized());

        mvc.perform(login("thr-alice", "right-pass-1")).andExpect(status().isTooManyRequests())
            .andExpect(header().exists("Retry-After"));

        mvc.perform(login("thr-bob", "wrong")).andExpect(status().isUnauthorized());
        mvc.perform(login("thr-bob", "right-pass-1")).andExpect(status().isNoContent());
    }

    @Test
    void csrfIsCheckedBeforeThrottleAndRejectedAttemptsDoNotCount() throws Exception {
        for (int i = 0; i < 5; i++) {
            mvc.perform(post("/api/auth/login").param("username", "thr-carol").param("password", "wrong"))
                .andExpect(status().isForbidden());
            mvc.perform(post("/api/auth/login").with(csrf().useInvalidToken()).param("username", "thr-carol").param("password", "wrong"))
                .andExpect(status().isForbidden());
        }
        // not locked: valid CSRF still reaches authentication
        mvc.perform(login("thr-carol", "wrong")).andExpect(status().isUnauthorized());
        mvc.perform(login("thr-carol", "right-pass-1")).andExpect(status().isNoContent());
    }
}
