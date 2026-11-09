package com.umameats.model;

import lombok.Data;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbBean;

/**
 * External courier snapshot on an order. Null on every UmaMeats-driver trip.
 * Dynamo is schemaless, so orders written before this field exist unchanged.
 */
@Data
@DynamoDbBean
public class CourierJob {
    private String provider;
    private String state;
    private String quoteId;
    private Long quoteFeeCents;
    private String quoteExpiresAt;
    private Long chargedDeliveryFeeCents;
    private Long tipCents;
    private String providerDeliveryId;
    private Long providerFeeCents;
    private String courierName;
    private String courierPhone;
    private String trackingUrl;
    private Double lat;
    private Double lng;
    private String createIdempotencyKey;
    private String lastEventId;
    /** 1 on the first provider. 2 after the single fallback attempt. */
    private Integer attempt;
    private String vehicle;
}
