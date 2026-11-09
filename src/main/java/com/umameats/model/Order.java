package com.umameats.model;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.umameats.service.LocalDateTimeAttributeConverter;

import lombok.Data;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbBean;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbConvertedBy;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbPartitionKey;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbSecondaryPartitionKey;

@Data
@DynamoDbBean
public class Order {
    private String orderId;
    private String storeId;
    private String customerId;
    private String driverId;
    private String paymentIntentId;
    private List<OrderItem> items;
    private DeliveryAddress deliveryAddress;
    private String paymentMethod;
    private OrderStatus status;
    private LocalDateTime orderDate;
    private Long totalAmount;
    private Long subtotal;
    private Long serviceFee;
    private Long platformFee;
    private Long taxAmount;
    private Double taxRate;
    private String taxBreakdown;
    private String specialInstructions;
    private String paymentMethodId;
    private BillingDetails billingDetails;
    private String storeName;
    private String storePhone;
    private String pickupAddress;
    private Double restaurantLat;
    private Double restaurantLng;
    private Long deliveryFee;
    /** What the customer is actually charged for delivery (may be $0 with membership). Driver payout uses `deliveryFee`. */
    private Long customerDeliveryFee;
    private Long tip;
    private String assignedDriverId;
    private String assignedDriverName;
    private String assignedDriverPhone;
    private String deliveryStatus;
    private Long assignedAt;
    private Long acceptedAt;
    private Set<String> declinedByDrivers;

    /** MERCHANT_PREPARES | DRIVER_SHOPS — snapshot from store at create. */
    private String fulfillmentMode;
    /** Canonical MERCHANT_TYPE_* snapshot. */
    private String merchantType;
    /** CONTACT | BEST_MATCH | REFUND */
    private String customerSubstitutionPreference;
    private Boolean requiresIsothermalBag;
    private Long shoppingStartedAt;
    /** Prep promise in minutes, including busy-mode extra and a one-time delay. */
    private Integer prepTimeMinutes;
    /** True after the kitchen delays this ticket once. */
    private Boolean delayUsed;
    /** Epoch millis when the diner asked for the order. Null means as soon as possible. */
    private Long scheduledFor;
    private String pickupNote;
    private java.util.List<OrderAdjustment> adjustments;
    private Long shoppingCompletedAt;
    /** Epoch ms when the AWAITING_SHOPPING_APPROVAL review window started; drives 10-minute auto-approve. */
    private Long shoppingApprovalRequestedAt;
    /** Customer-provided note when requesting changes to picked/substituted items. */
    private String shoppingChangeRequestNote;
    private Boolean isothermalBagConfirmed;
    private String bagPhotoUrl;
    /** JSON or comma-separated checklist keys completed by driver. */
    private String coldChainChecklist;
    private Long qualityConfirmedAt;
    private String proofOfDeliveryUrl;
    private String deliveryPin;
    /** External courier (Uber Direct / DoorDash Drive). Null when an UmaMeats driver runs the trip. */
    private CourierJob courierJob;
    private Long deliveredAt;
    /** Last published absolute arrival clock (epoch ms) from the ETA engine. */
    private Long lastArrivesAtMs;

    @DynamoDbConvertedBy(DeliveryPinAttributeConverter.class)
    public String getDeliveryPin() {
        return deliveryPin;
    }

    @DynamoDbPartitionKey
    public String getOrderId() {
        return orderId;
    }

    @DynamoDbSecondaryPartitionKey(indexNames = "store-orders-index")
    public String getStoreId() {
        return storeId;
    }

    @DynamoDbSecondaryPartitionKey(indexNames = "customer-orders-index")
    public String getCustomerId() {
        return customerId;
    }

    @DynamoDbSecondaryPartitionKey(indexNames = "driver-orders-index")
    public String getDriverId() {
        return driverId;
    }

    @DynamoDbSecondaryPartitionKey(indexNames = "status-index")
    public OrderStatus getStatus() {
        return status;
    }

    /**
     * Stored naive but always generated in UTC, so serialize with an explicit
     * {@code Z}. Without it JavaScript clients parse the value as local time and
     * render every order shifted by the viewer's UTC offset. Millisecond
     * precision keeps the string within what {@code Date.parse} accepts.
     */
    @DynamoDbConvertedBy(LocalDateTimeAttributeConverter.class)
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
    public LocalDateTime getOrderDate() {
        return orderDate;
    }
}
