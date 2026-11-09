package com.umameats.fulfillment;

public record CourierDelivery(
        ProviderId provider,
        String providerDeliveryId,
        String quoteId,
        Long feeCents,
        String quoteExpiresAt,
        String status,
        String courierName,
        String courierPhone,
        String trackingUrl
) {
}
