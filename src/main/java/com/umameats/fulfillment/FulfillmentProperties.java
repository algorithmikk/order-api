package com.umameats.fulfillment;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * External courier dispatch. Default off, so a ready kitchen order still
 * opens the UmaMeats driver marketplace.
 */
@ConfigurationProperties(prefix = "fulfillment.external")
public class FulfillmentProperties {

    private boolean enabled = false;
    private String secretName = "prod/uber-direct";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getSecretName() {
        return secretName;
    }

    public void setSecretName(String secretName) {
        this.secretName = secretName;
    }
}
