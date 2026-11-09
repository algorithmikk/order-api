package com.umameats.fulfillment;

import com.umameats.service.SecretsManagerService;
import org.springframework.stereotype.Component;

/**
 * Sandbox and production Uber Direct keys. Environment wins, then Secrets Manager
 * {@code prod/uber-direct}. Production keys stay empty until Jay supplies them.
 */
@Component
public class UberCredentials {

    private final SecretsManagerService secrets;
    private final FulfillmentProperties properties;

    public UberCredentials(SecretsManagerService secrets, FulfillmentProperties properties) {
        this.secrets = secrets;
        this.properties = properties;
    }

    public String customerId() {
        return read("UBER_DIRECT_CUSTOMER_ID");
    }

    public String clientId() {
        return read("UBER_DIRECT_CLIENT_ID");
    }

    public String clientSecret() {
        return read("UBER_DIRECT_CLIENT_SECRET");
    }

    public String webhookSigningKey() {
        return read("UBER_DIRECT_WEBHOOK_SIGNING_KEY");
    }

    public boolean configured() {
        return present(customerId()) && present(clientId()) && present(clientSecret());
    }

    private String read(String key) {
        String fromEnv = System.getenv(key);
        if (present(fromEnv)) {
            return fromEnv.trim();
        }
        String stored = secrets.getSecretValue(properties.getSecretName(), key);
        return present(stored) ? stored.trim() : null;
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
