/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.anonymous;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

import net.soht2.server.config.SecurityConfig;
import net.soht2.server.config.Soht2ServerConfig;
import net.soht2.server.service.WsTicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.WebApplicationContext;

@WebMvcTest({SecurityConfig.class, Soht2ServerConfig.class, WsTicketController.class})
@ActiveProfiles("test")
@WithMockUser(username = "system", password = "test", authorities = "USER")
class WsTicketControllerTest {

  @Autowired MockMvc mockMvc;
  @Autowired WebApplicationContext webApplicationContext;

  @MockitoBean WsTicketService wsTicketService;

  @SuppressWarnings("SpringTestingOverridenBeanResolveInspection")
  @MockitoBean
  UserDetailsService userDetailsService;

  @BeforeEach
  void setup() {
    mockMvc =
        webAppContextSetup(webApplicationContext)
            .apply(springSecurity())
            .defaultRequest(get("/").with(user("system").authorities(() -> "USER")))
            .build();
  }

  @Test
  void issueTicket_OK() throws Exception {
    when(wsTicketService.issue(any(Authentication.class))).thenReturn("ticket-123");

    mockMvc
        .perform(post("/api/ws-ticket").with(csrf()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.ticket").value("ticket-123"));

    verify(wsTicketService).issue(any(Authentication.class));
  }

  @Test
  void issueTicket_unauthenticated_UNAUTHORIZED() throws Exception {
    mockMvc
        .perform(post("/api/ws-ticket").with(anonymous()).with(csrf()))
        .andExpect(status().isUnauthorized());

    verifyNoInteractions(wsTicketService);
  }
}
