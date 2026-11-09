package com.umameats.fulfillment;

import java.util.Optional;

/**
 * One courier network. Order-api depends on this contract, not on Uber or DoorDash HTTP.
 */
public interface FulfillmentProvider {

    ProviderId id();

    /** False when the credentials for this network are absent. */
    boolean configured();

    CourierDelivery create(CreateDeliveryRequest request);

    void cancel(String providerDeliveryId);

    Optional<CourierUpdate> parseWebhook(String rawBody, String signature);
}
