package com.flipkart.drift.worker.flipkart.auth;

import com.flipkart.drift.sdk.spi.auth.TokenProvider;
import com.flipkart.authn.AuthTokenService;
import com.netflix.config.DynamicProperty;
import lombok.extern.slf4j.Slf4j;

/**
 * Sample of TokenProvider implementaion. For reference only.
 */
@Slf4j
public class FlipkartTokenProvider implements TokenProvider {
    private AuthTokenService tokenService;

    public void FlipkartABTestingProvider() {
        // No-arg constructor required for ServiceLoader
    }

    @Override
    public void init() {
        try {
            // Fetch configuration from DynamicProperty
            String clientUrl = DynamicProperty.getInstance("auth.client.url").getString();
            String clientId = DynamicProperty.getInstance("auth.client.name").getString();
            String clientSecret = DynamicProperty.getInstance("auth.client.secret").getString();

            // MI needs only url + clientId; clientSecret is optional
            if (clientUrl == null || clientId == null) {
                log.error("Missing required authentication configuration: auth.client.url or auth.client.name");
                throw new RuntimeException("Missing authentication configuration");
            }

            log.info("Initializing Flipkart AuthTokenService with clientUrl: {}, clientId: {}", clientUrl, clientId);

            // MI: no secret. Optional secret path only for fallback.
            if (hasExplicitClientSecret(clientSecret)) {
                AuthTokenService.init(clientUrl, clientId, clientSecret);
            } else {
                AuthTokenService.init(clientUrl, clientId);
            }

            tokenService = AuthTokenService.getInstance();
            
            log.info("Flipkart AuthTokenService initialized successfully");
        } catch (Exception e) {
            log.error("Failed to initialize FlipkartTokenProvider", e);
            throw new RuntimeException("FlipkartTokenProvider initialization failed", e);
        }
    }

    @Override
    public String getAuthToken(String targetClientId) {
        if (tokenService == null) {
            log.error("FlipkartTokenProvider not initialized");
            return "";
        }
        try {
            String token = tokenService.fetchToken(targetClientId).toAuthorizationHeader();
            log.info("Token generated for client: {}", targetClientId);
            return token;
        } catch (Exception e) {
            log.error("Failed to generate token for client: {}", targetClientId, e);
            return "";
        }
    }

    @Override
    public boolean isInitialized() {
        return tokenService != null && tokenService.isInitialized();
    }

    private static boolean hasExplicitClientSecret(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String v = value.trim();
        return !v.equals("${AUTH_CLIENT_SECRET}")
                && !v.equals("${env:AUTH_CLIENT_SECRET}");
    }
}

