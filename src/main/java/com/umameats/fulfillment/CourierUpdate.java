package com.umameats.fulfillment;

import com.umameats.model.OrderStatus;

/**
 * Provider webhook reduced to the fields order-api already knows how to store.
 * {@code orderStatus} is null when the event must not move the ticket
 * (pending, canceled, returned, location-only).
 */
public record CourierUpdate(
        String eventId,
        String externalOrderId,
        String providerDeliveryId,
        ProviderId provider,
        String sharedStatus,
        OrderStatus orderStatus,
        String courierName,
        String courierPhone,
        String trackingUrl,
        Double lat,
        Double lng,
        Long feeCents,
        boolean terminalFailure
) {
}
