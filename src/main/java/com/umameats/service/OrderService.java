package com.umameats.service;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.umameats.client.EventApiClient;
import com.umameats.client.PaymentApiClient;
import com.umameats.fulfillment.CourierDispatch;
import com.umameats.fulfillment.CourierUpdate;
import com.umameats.kafka.OrderEventProducer;

import com.umameats.model.CourierJob;
import com.umameats.model.DeliveryAddress;
import com.umameats.model.DeliveryEvent;
import com.umameats.model.DeliveryPinAttributeConverter;
import com.umameats.model.EventRequest;
import com.umameats.model.FulfillmentMode;
import com.umameats.model.Order;
import com.umameats.model.OrderAdjustment;
import com.umameats.model.OrderCreatedEvent;
import com.umameats.model.OrderItem;
import com.umameats.model.OrderStatus;
import com.umameats.model.ReorderSuggestion;
import com.umameats.model.PickStatus;
import com.umameats.model.TemperatureClass;
import com.umameats.model.TransactionRequest;
import com.umameats.repository.OrderRepository;

import lombok.extern.slf4j.Slf4j;

import java.util.stream.Collectors;
import java.util.Map;

@Slf4j
@Service
public class OrderService {
    private final OrderRepository orderRepository;
    private final PaymentApiClient paymentApiClient;
    private final EventApiClient eventApiClient;
    private final OrderEventProducer orderEventProducer;
    private final GeocodingService geocodingService;
    private final PricingService pricingService;
    private final TaxService taxService;
    private final TasteProfileService tasteProfileService;
    private final CourierDispatch courierDispatch;

    /** Customer review window before shopping is auto-approved. */
    private static final long SHOPPING_APPROVAL_AUTO_APPROVE_MS = 10 * 60 * 1000L;

    private static final SecureRandom DELIVERY_PIN_RANDOM = new SecureRandom();

    public OrderService(OrderRepository orderRepository,
                        PaymentApiClient paymentApiClient,
                        EventApiClient eventApiClient,
                        OrderEventProducer orderEventProducer,
                        GeocodingService geocodingService,
                        PricingService pricingService,
                        TaxService taxService,
                        TasteProfileService tasteProfileService,
                        CourierDispatch courierDispatch) {
        this.orderRepository = orderRepository;
        this.paymentApiClient = paymentApiClient;
        this.eventApiClient = eventApiClient;
        this.orderEventProducer = orderEventProducer;
        this.geocodingService = geocodingService;
        this.pricingService = pricingService;
        this.taxService = taxService;
        this.tasteProfileService = tasteProfileService;
        this.courierDispatch = courierDispatch;
    }

    public Order createOrder(Order order) {
        // Geocode delivery address if coordinates are missing
        if (order.getDeliveryAddress() != null) {
            DeliveryAddress address = order.getDeliveryAddress();
            log.info("=== GEOCODING CHECK ===");
            log.info("Address components received:");
            log.info("  Street: '{}'", address.getStreet());
            log.info("  City: '{}'", address.getCity());
            log.info("  State: '{}'", address.getState());
            log.info("  ZipCode: '{}'", address.getZipCode());
            log.info("  Country: '{}'", address.getCountry());
            log.info("  Current Lat: {}", address.getLatitude());
            log.info("  Current Lng: {}", address.getLongitude());

            if (address.getLatitude() == null || address.getLongitude() == null) {
                log.info("Coordinates are NULL, starting geocoding...");
                GeocodingService.Coordinates coords = geocodingService.geocode(
                    address.getStreet(),
                    address.getCity(),
                    address.getState(),
                    address.getZipCode(),
                    address.getCountry()
                );

                if (coords != null) {
                    address.setLatitude(coords.getLatitude());
                    address.setLongitude(coords.getLongitude());
                    log.info("✅ Geocoding SUCCESS: ({}, {})", coords.getLatitude(), coords.getLongitude());
                } else {
                    log.warn("❌ Geocoding FAILED - coordinates will be null");
                }
            } else {
                log.info("Coordinates already present, skipping geocoding");
            }
            log.info("======================");
        }

        // Fetch store coordinates BEFORE creating order
        Map<String, Object> storeInfo = fetchStoreInfo(order.getStoreId());
        if (storeIsPaused(storeInfo)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This kitchen has paused new orders. Try again when they resume.");
        }
        if (!storeAcceptsDinerOrders(storeInfo)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This kitchen is not taking UmaMeats orders yet. The owner still needs to finish payouts and open the store.");
        }
        Double restaurantLat = null;
        Double restaurantLng = null;
        String pickupAddress = null;
        String storeName = null;
        String storePhone = null;
        if (storeInfo != null) {
            restaurantLat = storeInfo.get("latitude") != null ? ((Number) storeInfo.get("latitude")).doubleValue() : null;
            restaurantLng = storeInfo.get("longitude") != null ? ((Number) storeInfo.get("longitude")).doubleValue() : null;
            pickupAddress = formatStoreAddress(storeInfo);
            storeName = (String) storeInfo.get("name");
            storePhone = (String) storeInfo.get("phone");

            // If store doesn't have coordinates, geocode the address
            if ((restaurantLat == null || restaurantLng == null) && pickupAddress != null && !pickupAddress.isEmpty()) {
                log.info("Store {} missing coordinates, geocoding address: {}", order.getStoreId(), pickupAddress);
                try {
                    GeocodingService.Coordinates coords = geocodingService.geocode(pickupAddress);
                    if (coords != null) {
                        restaurantLat = coords.getLatitude();
                        restaurantLng = coords.getLongitude();
                        log.info("Geocoded store address to ({}, {})", restaurantLat, restaurantLng);
                    } else {
                        log.warn("Failed to geocode store address: {}", pickupAddress);
                    }
                } catch (Exception e) {
                    log.error("Error geocoding store address: {}", pickupAddress, e);
                }
            }

            log.info("Fetched restaurant info for store {}: name={}, phone={}, address={}, coordinates=({}, {})",
                order.getStoreId(), storeName, storePhone, pickupAddress, restaurantLat, restaurantLng);
            order.setPrepTimeMinutes(promisedPrepMinutes(storeInfo));
            if (storeInfo.get("pickupNote") != null) {
                order.setPickupNote(String.valueOf(storeInfo.get("pickupNote")));
            }
            rejectOutsideOwnDriverRadius(storeInfo, restaurantLat, restaurantLng, order);
        } else {
            log.warn("Failed to fetch restaurant info for store {}", order.getStoreId());
        }

        // Create order with coordinates
        order.setOrderId(UUID.randomUUID().toString());
        order.setOrderDate(LocalDateTime.now());
        order.setStatus(OrderStatus.PENDING_PAYMENT);
        ensureDeliveryPin(order);

        // Save restaurant info to Order
        order.setRestaurantLat(restaurantLat);
        order.setRestaurantLng(restaurantLng);
        order.setPickupAddress(pickupAddress);
        order.setStoreName(storeName);
        order.setStorePhone(storePhone);

        // Fulfillment snapshot (grocery vs restaurant)
        applyFulfillmentSnapshot(order, storeInfo);

        // === PRICING CALCULATION ===
        // Calculate subtotal from items (server-side validation)
        long subtotal = pricingService.calculateSubtotal(order.getItems());
        order.setSubtotal(subtotal);

        // Calculate delivery fee (use frontend value if provided and valid, otherwise calculate)
        // Founding members (Stripe subscription) get $0 delivery — verified server-side.
        boolean foundingPerk = paymentApiClient.hasFoundingDeliveryPerk(order.getCustomerId());
        Long frontendDeliveryFee = order.getDeliveryFee();
        long deliveryFee;
        long customerDeliveryFee;
        if (foundingPerk) {
            customerDeliveryFee = 0L;
            deliveryFee = frontendDeliveryFee != null && frontendDeliveryFee > 0 ? frontendDeliveryFee : pricingService.calculateDeliveryFeeFromSubtotal(subtotal);
            log.info("Founding member perk applied — delivery fee $0 for customer {}, driver payout: {} cents", order.getCustomerId(), deliveryFee);
        } else if (frontendDeliveryFee != null && frontendDeliveryFee > 0) {
            // Validate frontend delivery fee is within acceptable range
            long calculatedFee = pricingService.calculateDeliveryFeeFromSubtotal(subtotal);
            // Allow up to 20% variance from calculated fee (for distance-based adjustments)
            if (frontendDeliveryFee >= calculatedFee * 0.8 && frontendDeliveryFee <= calculatedFee * 1.5) {
                deliveryFee = frontendDeliveryFee;
                log.info("Using frontend delivery fee: {} cents (calculated: {} cents)", deliveryFee, calculatedFee);
            } else {
                deliveryFee = calculatedFee;
                log.warn("Frontend delivery fee {} cents out of range, using calculated: {} cents",
                        frontendDeliveryFee, calculatedFee);
            }
            customerDeliveryFee = deliveryFee;
        } else {
            deliveryFee = pricingService.calculateDeliveryFeeFromSubtotal(subtotal);
            customerDeliveryFee = deliveryFee;
            log.info("Calculated delivery fee: {} cents", deliveryFee);
        }
        order.setDeliveryFee(deliveryFee);
        order.setCustomerDeliveryFee(customerDeliveryFee);

        // Calculate service fee
        long serviceFee = pricingService.calculateServiceFee(subtotal);
        order.setServiceFee(serviceFee);

        // Validate tip (use frontend value, validate it)
        long tip = pricingService.validateTip(order.getTip());
        order.setTip(tip);

        // Calculate platform fee (for accounting)
        long platformFee = pricingService.calculatePlatformFee(subtotal);
        order.setPlatformFee(platformFee);

        // Calculate tax based on delivery address
        String country = null;
        String province = null;
        if (order.getDeliveryAddress() != null) {
            country = order.getDeliveryAddress().getCountry();
            province = order.getDeliveryAddress().getState();
        }
        TaxService.TaxResult taxResult = taxService.calculateTax(subtotal, customerDeliveryFee, serviceFee, country, province);
        order.setTaxAmount(taxResult.getTotalTax());
        order.setTaxRate(taxResult.getTaxRate());
        order.setTaxBreakdown(taxResult.toBreakdownJson());

        // Calculate total amount (server-side to prevent tampering)
        long totalAmount = subtotal + customerDeliveryFee + serviceFee + tip + taxResult.getTotalTax();
        order.setTotalAmount(totalAmount);

        log.info("=== PRICING CALCULATED ===");
        log.info("  Subtotal: {} cents", subtotal);
        log.info("  Delivery Fee (customer): {} cents", customerDeliveryFee);
        log.info("  Delivery Fee (driver payout): {} cents", deliveryFee);
        log.info("  Service Fee: {} cents", serviceFee);
        log.info("  Tip: {} cents", tip);
        log.info("  Tax: {} cents ({})", taxResult.getTotalTax(), taxResult.getBreakdown());
        log.info("  Platform Fee: {} cents (from restaurant)", platformFee);
        log.info("  TOTAL: {} cents", totalAmount);
        log.info("==========================");

        Order savedOrder = orderRepository.save(order);
        log.info("Created order {} with restaurant coordinates ({}, {}) and customer coordinates ({}, {})",
            savedOrder.getOrderId(),
            restaurantLat,
            restaurantLng,
            savedOrder.getDeliveryAddress() != null ? savedOrder.getDeliveryAddress().getLatitude() : null,
            savedOrder.getDeliveryAddress() != null ? savedOrder.getDeliveryAddress().getLongitude() : null
        );

        // Build OrderCreatedEvent with coordinates
        OrderCreatedEvent orderCreatedEvent = OrderCreatedEvent.builder()
                .orderId(savedOrder.getOrderId())
                .restaurantId(savedOrder.getStoreId())
                .restaurantLat(restaurantLat)
                .restaurantLng(restaurantLng)
                .customerId(savedOrder.getCustomerId())
                .customerLat(savedOrder.getDeliveryAddress() != null ? savedOrder.getDeliveryAddress().getLatitude() : null)
                .customerLng(savedOrder.getDeliveryAddress() != null ? savedOrder.getDeliveryAddress().getLongitude() : null)
                .createdAt(System.currentTimeMillis())
                .deliveryPreference(storeInfo != null ? (String) storeInfo.get("deliveryPreference") : null)
                .build();

        // Publish order created event to Kafka
        orderEventProducer.publishOrderCreated(savedOrder.getOrderId(), orderCreatedEvent);
        log.info("Published ORDER_CREATED event for orderId: {} with coordinates (restaurant: {}, {}, customer: {}, {})",
                savedOrder.getOrderId(), restaurantLat, restaurantLng,
                orderCreatedEvent.getCustomerLat(), orderCreatedEvent.getCustomerLng());

        // Checkout Session flow: the Stripe Checkout Session is the sole charge, so skip the
        // auto PaymentIntent here. The order stays PENDING_PAYMENT until the session is paid
        // (confirmed via the verify endpoint / checkout.session.completed webhook -> PAYMENT_SUCCESS).
        if ("pending_checkout".equals(savedOrder.getPaymentMethodId())) {
            log.info("Order {} created as PENDING_PAYMENT; payment handled via Stripe Checkout Session", savedOrder.getOrderId());
            return savedOrder;
        }

        // Fetch store's connected account ID for direct transfer
        String connectedAccountId = fetchStoreConnectedAccountId(savedOrder.getStoreId());

        // Create payment transaction with full payment details including split info
        TransactionRequest transactionRequest = TransactionRequest.builder()
            .orderId(savedOrder.getOrderId())
            .customerId(savedOrder.getCustomerId())
            .storeId(savedOrder.getStoreId())
            .amount(savedOrder.getTotalAmount())
            .paymentMethodId(savedOrder.getPaymentMethodId())
            .currency(savedOrder.getBillingDetails().getCurrency())
            .billingDetails(savedOrder.getBillingDetails())
            .connectedAccountId(connectedAccountId)  // Add connected account for direct transfer
            // Payment split fields - driver portion stays on platform for later transfer
            .subtotal(savedOrder.getSubtotal())
            .deliveryFee(savedOrder.getDeliveryFee())
            .tipAmount(savedOrder.getTip())
            .serviceFee(savedOrder.getServiceFee())
            .build();

        log.info("Payment split for order {}: subtotal={}, deliveryFee={}, tip={}, serviceFee={}, total={}",
            savedOrder.getOrderId(), savedOrder.getSubtotal(), savedOrder.getDeliveryFee(),
            savedOrder.getTip(), savedOrder.getServiceFee(), savedOrder.getTotalAmount());

        // Call payment API
        paymentApiClient.createTransaction(transactionRequest, order.getCustomerId())
            .subscribe(
                transactionResponse -> {
                    // Payment success will be handled by PaymentEventConsumer
                    log.info("Payment transaction initiated for order: {}", savedOrder.getOrderId());
                },
                error -> {
                    // Payment failure will be handled by PaymentEventConsumer
                    log.error("Payment transaction failed for order: {}", savedOrder.getOrderId(), error);
                }
            );

        return savedOrder;
    }

    /**
     * Fetch store's Stripe Connect account ID from payment-api
     */
    private String fetchStoreConnectedAccountId(String storeId) {
        try {
            // Call payment-api to get store's payout method
            String url = "https://api.umameats.com/api/v1/payments/payout-methods/store/" + storeId;

            org.springframework.web.client.RestTemplate restTemplate = new org.springframework.web.client.RestTemplate();
            org.springframework.http.ResponseEntity<java.util.List> response = restTemplate.exchange(
                url,
                org.springframework.http.HttpMethod.GET,
                null,
                java.util.List.class
            );

            if (response.getBody() != null && !response.getBody().isEmpty()) {
                // Get the first (default) payout method
                java.util.Map<String, Object> payoutMethod = (java.util.Map<String, Object>) response.getBody().get(0);
                String connectedAccountId = (String) payoutMethod.get("connectedAccountId");

                if (connectedAccountId != null) {
                    log.info("Found connected account ID for store {}: {}", storeId, connectedAccountId);
                    return connectedAccountId;
                }
            }

            log.warn("No connected account found for store: {}", storeId);
            return null;

        } catch (Exception e) {
            log.error("Error fetching connected account for store {}: {}", storeId, e.getMessage());
            return null;
        }
    }

    /**
     * Fetch store information from store-api-rest
     */
    private Map<String, Object> fetchStoreInfo(String storeId) {
        try {
            String url = "https://api.umameats.com/api/v1/stores/" + storeId;

            org.springframework.web.client.RestTemplate restTemplate = new org.springframework.web.client.RestTemplate();
            org.springframework.http.ResponseEntity<Map> response = restTemplate.exchange(
                url,
                org.springframework.http.HttpMethod.GET,
                null,
                Map.class
            );

            if (response.getBody() != null) {
                log.info("Fetched store info for store {}", storeId);
                return response.getBody();
            }

            log.warn("No store info found for store: {}", storeId);
            return null;

        } catch (Exception e) {
            log.error("Error fetching store info for store {}: {}", storeId, e.getMessage());
            return null;
        }
    }

    private static void rejectOutsideOwnDriverRadius(
            Map<String, Object> storeInfo,
            Double restaurantLat,
            Double restaurantLng,
            Order order
    ) {
        if (!"OWN_DRIVERS_ONLY".equals(String.valueOf(storeInfo.get("deliveryPreference")))) {
            return;
        }
        Object rawRadius = storeInfo.get("deliveryRadiusKm");
        if (!(rawRadius instanceof Number radiusNumber) || radiusNumber.doubleValue() <= 0) {
            return;
        }
        DeliveryAddress address = order.getDeliveryAddress();
        if (address == null || address.getLatitude() == null || address.getLongitude() == null
                || restaurantLat == null || restaurantLng == null) {
            return;
        }
        double km = haversineKm(restaurantLat, restaurantLng, address.getLatitude(), address.getLongitude());
        if (km > radiusNumber.doubleValue()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This address is outside the kitchen's own-driver delivery area.");
        }
    }

    private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double earth = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return earth * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private static int promisedPrepMinutes(Map<String, Object> storeInfo) {
        int base = 20;
        Object raw = storeInfo.get("defaultPrepMinutes");
        if (raw instanceof Number number && number.intValue() >= 5) {
            base = number.intValue();
        }
        String level = storeInfo.get("busyLevel") == null ? "NORMAL" : String.valueOf(storeInfo.get("busyLevel"));
        int extra = switch (level) {
            case "BUSY" -> 10;
            case "VERY_BUSY" -> 20;
            default -> 0;
        };
        return base + extra;
    }

    private static boolean storeIsPaused(Map<String, Object> storeInfo) {
        if (storeInfo == null) {
            return false;
        }
        Object raw = storeInfo.get("pauseUntil");
        if (!(raw instanceof Number number)) {
            return false;
        }
        return number.longValue() > System.currentTimeMillis();
    }

    private static boolean storeAcceptsDinerOrders(Map<String, Object> storeInfo) {
        if (storeInfo == null) {
            return true;
        }
        String status = asString(storeInfo.get("status"));
        if ("CLAIM_DRAFT".equals(status) || "REMOVED".equals(status) || "REMOVAL_REQUESTED".equals(status)) {
            return false;
        }
        if (Boolean.FALSE.equals(asBoolean(storeInfo.get("isOpen")))) {
            return false;
        }
        String source = asString(storeInfo.get("onboardingSource"));
        if ("SELF_CLAIM".equals(source) && Boolean.FALSE.equals(asBoolean(storeInfo.get("payoutsReady")))) {
            return false;
        }
        return true;
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Boolean asBoolean(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        return null;
    }

    /**
     * Ready kitchen bag. External courier only when the flag is on and the
     * provider accepts the trip. Otherwise the existing marketplace event.
     */
    private void openForCourierOrMarketplace(Order order) {
        if (!courierDispatch.eligible(order)) {
            createAndSendDeliveryEvent(order);
            return;
        }
        CourierDispatch.DispatchOutcome outcome = courierDispatch.dispatch(order, pickupFor(order));
        if (!outcome.external()) {
            createAndSendDeliveryEvent(order);
            return;
        }
        CourierJob job = outcome.job();
        order.setCourierJob(job);
        order.setDeliveryStatus("COURIER_REQUESTED");
        order.setDriverId(null);
        order.setAssignedDriverId(null);
        order.setAssignedDriverName(job.getCourierName());
        order.setAssignedDriverPhone(job.getCourierPhone());
        orderRepository.save(order);
        log.info("Dispatched order {} to {}", order.getOrderId(), job.getProvider());
    }

    private CourierDispatch.StorePickup pickupFor(Order order) {
        Map<String, Object> store = fetchStoreInfo(order.getStoreId());
        if (store != null) {
            if (order.getStoreName() == null) {
                order.setStoreName(stringValue(store.get("name")));
            }
            if (order.getStorePhone() == null) {
                order.setStorePhone(stringValue(store.get("phoneNumber")));
            }
            if (order.getPickupAddress() == null) {
                order.setPickupAddress(formatStoreAddress(store));
            }
            if (order.getRestaurantLat() == null && store.get("latitude") instanceof Number lat) {
                order.setRestaurantLat(lat.doubleValue());
            }
            if (order.getRestaurantLng() == null && store.get("longitude") instanceof Number lng) {
                order.setRestaurantLng(lng.doubleValue());
            }
        }
        return new CourierDispatch.StorePickup(
                order.getStoreName(),
                order.getStorePhone(),
                store == null ? order.getPickupAddress() : stringValue(store.get("address")),
                store == null ? null : stringValue(store.get("city")),
                store == null ? null : stringValue(store.get("state")),
                store == null ? null : stringValue(store.get("zipCode")),
                "CA",
                order.getRestaurantLat(),
                order.getRestaurantLng()
        );
    }

    /**
     * Uber or DoorDash status onto the order. Does not set {@code driverId},
     * so Stripe Connect still pays only an UmaMeats driver.
     */
    public void applyCourierUpdate(CourierUpdate update) {
        if (update == null || update.externalOrderId() == null) {
            return;
        }
        Order order = orderRepository.findById(update.externalOrderId(), null).orElse(null);
        if (order == null) {
            log.info("Courier webhook for unknown order {}", update.externalOrderId());
            return;
        }
        if (order.getDriverId() != null && !order.getDriverId().isBlank()) {
            return;
        }
        CourierJob job = order.getCourierJob() == null ? new CourierJob() : order.getCourierJob();
        if (update.eventId() != null && update.eventId().equals(job.getLastEventId())) {
            return;
        }
        if (job.getProviderDeliveryId() != null
                && update.providerDeliveryId() != null
                && !job.getProviderDeliveryId().equals(update.providerDeliveryId())) {
            return;
        }
        job.setLastEventId(update.eventId());
        if (update.provider() != null) {
            job.setProvider(update.provider().name());
        }
        if (update.sharedStatus() != null) {
            job.setState(update.sharedStatus());
        }
        if (update.providerDeliveryId() != null) {
            job.setProviderDeliveryId(update.providerDeliveryId());
        }
        if (update.courierName() != null) {
            job.setCourierName(update.courierName());
            order.setAssignedDriverName(update.courierName());
        }
        if (update.courierPhone() != null) {
            job.setCourierPhone(update.courierPhone());
            order.setAssignedDriverPhone(update.courierPhone());
        }
        if (update.trackingUrl() != null) {
            job.setTrackingUrl(update.trackingUrl());
        }
        if (update.lat() != null) {
            job.setLat(update.lat());
        }
        if (update.lng() != null) {
            job.setLng(update.lng());
        }
        if (update.feeCents() != null) {
            job.setProviderFeeCents(update.feeCents());
        }
        order.setCourierJob(job);
        order.setDriverId(null);

        if (update.terminalFailure()) {
            CourierJob failedOver = courierDispatch.failover(order, pickupFor(order)).orElse(null);
            if (failedOver != null) {
                order.setCourierJob(failedOver);
                order.setDeliveryStatus("COURIER_REQUESTED");
                order.setAssignedDriverName(failedOver.getCourierName());
                order.setAssignedDriverPhone(failedOver.getCourierPhone());
                orderRepository.save(order);
                log.info("Courier failover for order {} to {}", order.getOrderId(), failedOver.getProvider());
                return;
            }
            order.setDeliveryStatus("COURIER_FAILED");
            job.setState("FAILED");
            orderRepository.save(order);
            log.info("Courier failed for order {}. Kitchen still has the ticket.", order.getOrderId());
            return;
        }

        OrderStatus next = update.orderStatus();
        if (next == null || next == order.getStatus()) {
            orderRepository.save(order);
            return;
        }
        OrderStatus previous = order.getStatus();
        order.setStatus(next);
        if (next == OrderStatus.DELIVERED) {
            order.setDeliveredAt(System.currentTimeMillis());
            order.setDeliveryStatus("DELIVERED");
        }
        Order saved = orderRepository.save(order);
        orderEventProducer.publishOrderStatusChange(saved.getOrderId(), next.toString(), saved);
        if (saved.getCustomerId() != null) {
            orderEventProducer.publishCustomerNotification(
                    saved.getCustomerId(),
                    saved.getOrderId(),
                    Map.of(
                            "eventType", "ORDER_STATUS_UPDATED",
                            "orderId", saved.getOrderId(),
                            "customerId", saved.getCustomerId(),
                            "oldStatus", previous == null ? "" : previous.toString(),
                            "newStatus", next.toString(),
                            "timestamp", System.currentTimeMillis()
                    ));
        }
        if (next == OrderStatus.DELIVERED && saved.getCustomerId() != null) {
            tasteProfileService.rebuildAsync(saved.getCustomerId());
        }
    }

    private static String stringValue(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }

    /**
     * Creates and sends a delivery event for the given order
     *
     * @param order The order to create a delivery event for
     */
    private void createAndSendDeliveryEvent(Order order) {
        try {
            // Fetch store info and populate order with pickup details
            Map<String, Object> storeInfo = fetchStoreInfo(order.getStoreId());
            if (storeInfo != null) {
                order.setStoreName((String) storeInfo.get("name"));
                order.setStorePhone((String) storeInfo.get("phoneNumber"));
                order.setPickupAddress(formatStoreAddress(storeInfo));
            }

            // Initialize delivery assignment status
            order.setDeliveryStatus("UNASSIGNED");
            order.setAssignedDriverId(null);
            order.setAssignedDriverName(null);
            order.setAssignedDriverPhone(null);
            order.setAssignedAt(null);
            order.setAcceptedAt(null);

            // Save the updated order with pickup details and delivery status
            orderRepository.save(order);
            log.info("Updated order {} with store pickup details and delivery status UNASSIGNED", order.getOrderId());

            // Create the delivery event
            DeliveryEvent deliveryEvent = createDeliveryEventFromOrder(order);

            // Create the event request
            EventRequest eventRequest = EventRequest.builder()
                .eventType("DELIVERY_EVENT")
                .eventSource("order-service")
                .payload(deliveryEvent)
                .timestamp(LocalDateTime.now())
                .build();

            // Send to the event API
            eventApiClient.createDeliveryEvent(order.getOrderId(), eventRequest)
                .subscribe(
                    response -> {
                        log.info("Delivery event created successfully for order: {}, eventId: {}",
                                order.getOrderId(), response.getEventId());
                        // Order status is already READY_FOR_PICKUP, no need to update again
                    },
                    error -> {
                        log.error("Failed to create delivery event for order: {}", order.getOrderId(), error);
                    }
                );
        } catch (Exception e) {
            log.error("Error creating delivery event for order: {}", order.getOrderId(), e);
        }
    }
    
    /**
     * Creates a delivery event object from an order
     *
     * @param order The order to create a delivery event from
     * @return A delivery event populated with order data
     */
    private DeliveryEvent createDeliveryEventFromOrder(Order order) {
        // Generate a delivery ID
        String deliveryId = UUID.randomUUID().toString();

        // Convert delivery address to location
        DeliveryEvent.Location deliveryLocation = convertAddressToLocation(order.getDeliveryAddress());

        // Fetch store info and create pickup location
        DeliveryEvent.Location pickupLocation = null;
        Map<String, Object> storeInfo = fetchStoreInfo(order.getStoreId());
        if (storeInfo != null) {
            // Extract coordinates from store info (may be null if not geocoded yet)
            Double storeLat = storeInfo.get("latitude") != null ? ((Number) storeInfo.get("latitude")).doubleValue() : 0.00;
            Double storeLng = storeInfo.get("longitude") != null ? ((Number) storeInfo.get("longitude")).doubleValue() : 0.00;

            pickupLocation = DeliveryEvent.Location.builder()
                    .address((String) storeInfo.get("address"))
                    .city((String) storeInfo.get("city"))
                    .state((String) storeInfo.get("state"))
                    .postalCode((String) storeInfo.get("zipCode"))
                    .latitude(storeLat)
                    .longitude(storeLng)
                    .formattedAddress(formatStoreAddress(storeInfo))
                    .build();
        }

        // Create order items for the payload
        List<DeliveryEvent.OrderItem> orderItems = convertOrderItems(order.getItems());

        // Create order info
        DeliveryEvent.OrderInfo orderInfo = DeliveryEvent.OrderInfo.builder()
                .orderId(order.getOrderId())
                .items(orderItems)
                .orderTotal(order.getTotalAmount().doubleValue() / 100) // Convert cents to dollars
                .isPrepaid(true)
                .paymentMethod(order.getPaymentMethod())
                .build();

        // Build and return the delivery event
        return DeliveryEvent.builder()
                .deliveryId(deliveryId)
                .orderId(order.getOrderId())
                .customerId(order.getCustomerId())
                .restaurantId(order.getStoreId())
                .status(DeliveryEvent.DeliveryStatus.PENDING_ASSIGNMENT)
                .createdAt(LocalDateTime.now())
                .pickupLocation(pickupLocation)
                .deliveryLocation(deliveryLocation)
                .specialInstructions(order.getSpecialInstructions())
                .orderInfo(orderInfo)
                .build();
    }

    /**
     * Format store address into a single string
     */
    private String formatStoreAddress(Map<String, Object> storeInfo) {
        if (storeInfo == null) {
            return null;
        }

        StringBuilder address = new StringBuilder();

        String storeName = (String) storeInfo.get("name");
        if (storeName != null && !storeName.isEmpty()) {
            address.append(storeName).append(", ");
        }

        String street = (String) storeInfo.get("address");
        if (street != null && !street.isEmpty()) {
            address.append(street);
        }

        String city = (String) storeInfo.get("city");
        String state = (String) storeInfo.get("state");
        String zipCode = (String) storeInfo.get("zipCode");

        if (city != null || state != null || zipCode != null) {
            address.append(", ");
            if (city != null) address.append(city);
            if (state != null) address.append(", ").append(state);
            if (zipCode != null) address.append(" ").append(zipCode);
        }

        return address.toString();
    }
    
    private List<DeliveryEvent.OrderItem> convertOrderItems(List<OrderItem> items) {
        if (items == null) {
            return List.of();
        }
        
        return items.stream()
                .<DeliveryEvent.OrderItem>map(item -> DeliveryEvent.OrderItem.builder()
                        .itemId(item.getItemId())
                        .itemName(item.getItemName())
                        .quantity(item.getQuantity())
                        .specialInstructions(item.getSpecialInstructions())
                        .build())
                .collect(Collectors.toList());
    }
    
    /**
     * Converts a delivery address to a location object
     */
    private DeliveryEvent.Location convertAddressToLocation(DeliveryAddress address) {
        if (address == null) {
            return null;
        }

        return DeliveryEvent.Location.builder()
                .address(address.getStreet())
                .city(address.getCity())
                .state(address.getState())
                .postalCode(address.getZipCode())
                .latitude(address.getLatitude() != null ? address.getLatitude() : 0.00)
                .longitude(address.getLongitude() != null ? address.getLongitude() : 0.00)
                .build();
    }

    public Order getOrder(String orderId, String customerId) {
        Order order = orderRepository.findById(orderId, customerId)
                .orElseThrow(() -> new RuntimeException("Order not found"));
        order = maybeAutoApproveShopping(order);
        return ensureDeliveryPinPersisted(order);
    }

    public List<Order> getCustomerOrders(String customerId) {
        return orderRepository.findByCustomerId(customerId).stream()
                .sorted(Comparator.comparing(Order::getOrderDate, Comparator.nullsLast(Comparator.reverseOrder())))
                .collect(Collectors.toList());
    }

    public List<ReorderSuggestion> getReorderSuggestions(String customerId) {
        Map<String, ReorderSuggestion> byStore = new HashMap<>();
        for (Order order : getCustomerOrders(customerId)) {
            if (order.getStatus() != OrderStatus.DELIVERED || order.getStoreId() == null) {
                continue;
            }
            String lastItem = "";
            List<String> names = new java.util.ArrayList<>();
            if (order.getItems() != null) {
                for (OrderItem item : order.getItems()) {
                    if (item.getItemName() != null) {
                        names.add(item.getItemName());
                        lastItem = item.getItemName();
                    }
                }
            }
            ReorderSuggestion existing = byStore.get(order.getStoreId());
            if (existing == null) {
                byStore.put(order.getStoreId(), ReorderSuggestion.builder()
                        .storeId(order.getStoreId())
                        .storeName(order.getStoreName())
                        .lastItemName(lastItem)
                        .orderCount(1)
                        .itemNames(names)
                        .build());
            } else {
                existing.setOrderCount(existing.getOrderCount() + 1);
                if (existing.getLastItemName() == null || existing.getLastItemName().isBlank()) {
                    existing.setLastItemName(lastItem);
                }
            }
        }
        return byStore.values().stream()
                .sorted(Comparator.comparingInt(ReorderSuggestion::getOrderCount).reversed())
                .limit(8)
                .toList();
    }

    public List<Order> getStoreOrders(String storeId, String status) {
        return orderRepository.findByStoreIdAndStatus(storeId, status);
    }

    /**
     * Customer-facing view of a grocery order's shopping review: what the driver found/substituted
     * so the customer can approve it or ask for changes.
     */
    public Map<String, Object> getShoppingReview(Order order) {
        List<Map<String, Object>> items = order.getItems() == null
                ? List.of()
                : order.getItems().stream()
                        .map(item -> {
                            Map<String, Object> itemMap = new HashMap<>();
                            itemMap.put("itemId", item.getItemId());
                            itemMap.put("itemName", item.getItemName());
                            itemMap.put("quantity", item.getQuantity());
                            itemMap.put("pickStatus", item.getPickStatus());
                            itemMap.put("pickedQuantity", item.getPickedQuantity());
                            itemMap.put("substituteName", item.getSubstituteName());
                            return itemMap;
                        })
                        .collect(Collectors.toList());

        Map<String, Object> response = new HashMap<>();
        response.put("orderId", order.getOrderId());
        response.put("status", order.getStatus());
        response.put("shoppingApprovalRequestedAt", order.getShoppingApprovalRequestedAt());
        response.put("shoppingChangeRequestNote", order.getShoppingChangeRequestNote());
        response.put("items", items);
        return response;
    }

    /**
     * Customer approves the driver's shopping picks/substitutions — order moves on to SHOPPING_COMPLETE.
     */
    public Order approveShoppingReview(String orderId, String customerId) {
        Order order = orderRepository.findById(orderId, customerId)
                .orElseThrow(() -> new RuntimeException("Order not found"));
        if (!customerId.equals(order.getCustomerId())) {
            throw new RuntimeException("Access denied - order does not belong to this customer");
        }
        if (order.getStatus() != OrderStatus.AWAITING_SHOPPING_APPROVAL) {
            throw new RuntimeException("Order is not awaiting shopping approval");
        }

        order.setStatus(OrderStatus.SHOPPING_COMPLETE);
        order.setShoppingCompletedAt(System.currentTimeMillis());
        order.setShoppingApprovalRequestedAt(null);
        order.setShoppingChangeRequestNote(null);
        Order updatedOrder = orderRepository.save(order);

        orderEventProducer.publishOrderStatusChange(orderId, OrderStatus.SHOPPING_COMPLETE.toString(), updatedOrder);
        log.info("Customer {} approved shopping for order {}", customerId, orderId);

        return updatedOrder;
    }

    /**
     * Customer rejects the driver's shopping picks/substitutions — order goes back to DRIVER_SHOPPING
     * with a note for the driver to address before re-submitting for approval.
     */
    public Order requestShoppingChanges(String orderId, String customerId, String note) {
        Order order = orderRepository.findById(orderId, customerId)
                .orElseThrow(() -> new RuntimeException("Order not found"));
        if (!customerId.equals(order.getCustomerId())) {
            throw new RuntimeException("Access denied - order does not belong to this customer");
        }
        if (order.getStatus() != OrderStatus.AWAITING_SHOPPING_APPROVAL) {
            throw new RuntimeException("Order is not awaiting shopping approval");
        }

        order.setStatus(OrderStatus.DRIVER_SHOPPING);
        order.setShoppingChangeRequestNote(note);
        order.setShoppingApprovalRequestedAt(null);
        Order updatedOrder = orderRepository.save(order);

        orderEventProducer.publishOrderStatusChange(orderId, OrderStatus.DRIVER_SHOPPING.toString(), updatedOrder);
        log.info("Customer {} requested shopping changes for order {}: {}", customerId, orderId, note);

        return updatedOrder;
    }

    /**
     * Auto-advances an order stuck in AWAITING_SHOPPING_APPROVAL past the review window so drivers
     * aren't blocked indefinitely on a non-responsive customer. Safe to call on every customer read.
     */
    public Order maybeAutoApproveShopping(Order order) {
        if (order == null || order.getStatus() != OrderStatus.AWAITING_SHOPPING_APPROVAL) {
            return order;
        }
        Long requestedAt = order.getShoppingApprovalRequestedAt();
        if (requestedAt == null
                || System.currentTimeMillis() - requestedAt < SHOPPING_APPROVAL_AUTO_APPROVE_MS) {
            return order;
        }

        order.setStatus(OrderStatus.SHOPPING_COMPLETE);
        order.setShoppingCompletedAt(System.currentTimeMillis());
        order.setShoppingApprovalRequestedAt(null);
        Order updatedOrder = orderRepository.save(order);

        orderEventProducer.publishOrderStatusChange(
                order.getOrderId(), OrderStatus.SHOPPING_COMPLETE.toString(), updatedOrder);
        log.info("Auto-approved shopping review for order {} after 10 minute window", order.getOrderId());

        return updatedOrder;
    }

    public Order updateOrderStatus(String orderId, String customerId, OrderStatus newStatus) {
        Order order = getOrder(orderId, customerId);
        OrderStatus oldStatus = order.getStatus();
        order.setStatus(newStatus);
        ensureDeliveryPin(order);
        Order updatedOrder = orderRepository.save(order);

        // Publish order status change event
        orderEventProducer.publishOrderStatusChange(orderId, newStatus.toString(), updatedOrder);

        // Publish customer notification
        Map<String, Object> customerNotification = Map.of(
            "eventType", "ORDER_STATUS_UPDATED",
            "orderId", orderId,
            "customerId", customerId,
            "oldStatus", oldStatus.toString(),
            "newStatus", newStatus.toString(),
            "timestamp", System.currentTimeMillis()
        );
        orderEventProducer.publishCustomerNotification(customerId, orderId, customerNotification);
        if (newStatus == OrderStatus.DELIVERED) {
            tasteProfileService.rebuildAsync(customerId);
        }

        return updatedOrder;
    }

    /**
     * Updates order status by restaurant/store
     * Triggers delivery event when status becomes READY_FOR_PICKUP
     *
     * @param orderId The order ID
     * @param storeId The store ID (for authorization)
     * @param newStatus The new status
     * @return Updated order
     */
    public Order updateOrderStatusByRestaurant(String orderId, String storeId, OrderStatus newStatus) {
        // Find the order
        Order order = orderRepository.findById(orderId, null)
                .orElseThrow(() -> new RuntimeException("Order not found"));

        // Verify the store owns this order
        if (!order.getStoreId().equals(storeId)) {
            throw new RuntimeException("Access denied - order does not belong to this store");
        }

        // Launch proxy / grocery: no kitchen dashboard owns status transitions
        if (FulfillmentMode.isDriverProxy(order.getFulfillmentMode())
                || FulfillmentMode.isDriverShops(order.getFulfillmentMode())) {
            throw new RuntimeException(
                    "Kitchen status updates are not allowed for " + order.getFulfillmentMode() + " orders");
        }

        // Validate status transition
        validateRestaurantStatusTransition(order.getStatus(), newStatus);

        // Update status
        OrderStatus oldStatus = order.getStatus();
        order.setStatus(newStatus);
        ensureDeliveryPin(order);
        Order updatedOrder = orderRepository.save(order);

        log.info("Restaurant updated order {} status from {} to {}", orderId, oldStatus, newStatus);

        // Publish order status change event
        orderEventProducer.publishOrderStatusChange(orderId, newStatus.toString(), updatedOrder);

        // Publish customer notification
        Map<String, Object> customerNotification = Map.of(
            "eventType", "ORDER_STATUS_UPDATED",
            "orderId", orderId,
            "customerId", updatedOrder.getCustomerId(),
            "oldStatus", oldStatus.toString(),
            "newStatus", newStatus.toString(),
            "timestamp", System.currentTimeMillis()
        );
        orderEventProducer.publishCustomerNotification(updatedOrder.getCustomerId(), orderId, customerNotification);
        if (newStatus == OrderStatus.DELIVERED) {
            tasteProfileService.rebuildAsync(updatedOrder.getCustomerId());
        }

        // If status changed to READY_FOR_PICKUP, create and send delivery event
        if (newStatus == OrderStatus.READY_FOR_PICKUP && oldStatus != OrderStatus.READY_FOR_PICKUP) {
            log.info("Order {} is ready for pickup, creating delivery event", orderId);
            openForCourierOrMarketplace(updatedOrder);
        }

        return updatedOrder;
    }

    public Order recordAdjustment(String orderId, String storeId, OrderAdjustment adjustment) {
        if (adjustment == null || adjustment.getReason() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "An adjustment reason is required");
        }
        Order order = orderRepository.findById(orderId, null)
                .orElseThrow(() -> new RuntimeException("Order not found"));
        if (!order.getStoreId().equals(storeId)) {
            throw new RuntimeException("Access denied - order does not belong to this store");
        }
        if (adjustment.getStatus() == null) {
            adjustment.setStatus("OPEN");
        }
        java.util.List<OrderAdjustment> rows = order.getAdjustments() == null
                ? new java.util.ArrayList<>()
                : new java.util.ArrayList<>(order.getAdjustments());
        rows.add(adjustment);
        order.setAdjustments(rows);
        return orderRepository.save(order);
    }

    public Order delayOrderOnce(String orderId, String storeId, int minutes) {
        if (minutes != 5 && minutes != 10 && minutes != 20 && minutes != 30) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Delay must be 5, 10, 20, or 30 minutes");
        }
        Order order = orderRepository.findById(orderId, null)
                .orElseThrow(() -> new RuntimeException("Order not found"));
        if (!order.getStoreId().equals(storeId)) {
            throw new RuntimeException("Access denied - order does not belong to this store");
        }
        if (Boolean.TRUE.equals(order.getDelayUsed())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This order was already delayed once");
        }
        int current = order.getPrepTimeMinutes() == null ? 20 : order.getPrepTimeMinutes();
        order.setPrepTimeMinutes(current + minutes);
        order.setDelayUsed(true);
        Order saved = orderRepository.save(order);
        log.info("Restaurant delayed order {} by {} minutes", orderId, minutes);
        return saved;
    }

    /**
     * Validates that the restaurant can transition from old status to new status
     */
    private void validateRestaurantStatusTransition(OrderStatus oldStatus, OrderStatus newStatus) {
        // Restaurant can only update certain statuses
        if (oldStatus == OrderStatus.PENDING_PAYMENT || oldStatus == OrderStatus.PAYMENT_FAILED) {
            throw new RuntimeException("Cannot update order status - payment not completed");
        }

        // Valid transitions for restaurant:
        // CREATED -> PREPARING
        // PREPARING -> READY_FOR_PICKUP
        // Any -> CANCELLED

        if (newStatus == OrderStatus.CANCELLED) {
            return; // Can always cancel
        }

        if (oldStatus == OrderStatus.CREATED && newStatus == OrderStatus.PREPARING) {
            return; // Valid
        }

        if (oldStatus == OrderStatus.PREPARING && newStatus == OrderStatus.READY_FOR_PICKUP) {
            return; // Valid
        }

        // Allow going directly from CREATED to READY_FOR_PICKUP (skip PREPARING)
        if (oldStatus == OrderStatus.CREATED && newStatus == OrderStatus.READY_FOR_PICKUP) {
            return; // Valid
        }

        throw new RuntimeException("Invalid status transition from " + oldStatus + " to " + newStatus);
    }

    /**
     * Ops-only status force (admin token). Skips store ownership checks.
     * Supports restaurant transitions plus PENDING_PAYMENT → CREATED for demo seeding.
     */
    public Order opsUpdateStatus(String orderId, OrderStatus newStatus, boolean clearDriver,
                                 Double restaurantLat, Double restaurantLng) {
        Order order = orderRepository.findById(orderId, null)
                .orElseThrow(() -> new RuntimeException("Order not found"));

        OrderStatus oldStatus = order.getStatus();

        if (oldStatus == OrderStatus.PENDING_PAYMENT && newStatus == OrderStatus.CREATED) {
            // allowed for ops seed / payment bypass
        } else if (newStatus == OrderStatus.CANCELLED) {
            // always allowed
        } else if (oldStatus == newStatus) {
            // idempotent
        } else {
            validateRestaurantStatusTransition(oldStatus, newStatus);
        }

        order.setStatus(newStatus);
        ensureDeliveryPin(order);

        if (restaurantLat != null) {
            order.setRestaurantLat(restaurantLat);
        }
        if (restaurantLng != null) {
            order.setRestaurantLng(restaurantLng);
        }

        if (clearDriver || newStatus == OrderStatus.READY_FOR_PICKUP) {
            if (clearDriver) {
                order.setDriverId(null);
                order.setAssignedDriverId(null);
                order.setAssignedDriverName(null);
                order.setAssignedDriverPhone(null);
                order.setAssignedAt(null);
                order.setAcceptedAt(null);
                order.setDeliveryStatus("UNASSIGNED");
            }
        }

        Order updatedOrder = orderRepository.save(order);
        if (newStatus == OrderStatus.DELIVERED) {
            tasteProfileService.rebuildAsync(updatedOrder.getCustomerId());
        }

        // Kafka / delivery-event fan-out can block 60s on missing topic metadata.
        // Persist first, then publish off-thread so ops PATCH stays responsive.
        final OrderStatus finalOld = oldStatus;
        final OrderStatus finalNew = newStatus;
        final Order finalOrder = updatedOrder;
        Thread fanout = new Thread(() -> {
            try {
                orderEventProducer.publishOrderStatusChange(orderId, finalNew.toString(), finalOrder);

                if (finalOrder.getCustomerId() != null) {
                    orderEventProducer.publishCustomerNotification(
                            finalOrder.getCustomerId(),
                            orderId,
                            Map.of(
                                    "eventType", "ORDER_STATUS_UPDATED",
                                    "orderId", orderId,
                                    "customerId", finalOrder.getCustomerId(),
                                    "oldStatus", finalOld != null ? finalOld.toString() : "",
                                    "newStatus", finalNew.toString(),
                                    "timestamp", System.currentTimeMillis()
                            ));
                }

                if (finalNew == OrderStatus.CREATED && finalOld != OrderStatus.CREATED
                        && finalOrder.getStoreId() != null
                        && !FulfillmentMode.isDriverProxy(finalOrder.getFulfillmentMode())) {
                    orderEventProducer.publishStoreNotification(
                            finalOrder.getStoreId(),
                            orderId,
                            Map.of(
                                    "eventType", "NEW_ORDER",
                                    "orderId", orderId,
                                    "storeId", finalOrder.getStoreId(),
                                    "customerId", finalOrder.getCustomerId() != null ? finalOrder.getCustomerId() : "",
                                    "totalAmount", finalOrder.getTotalAmount() != null ? finalOrder.getTotalAmount() : 0L,
                                    "timestamp", System.currentTimeMillis()
                            ));
                }

                if (finalNew == OrderStatus.READY_FOR_PICKUP && finalOld != OrderStatus.READY_FOR_PICKUP) {
                    openForCourierOrMarketplace(finalOrder);
                }

                if (FulfillmentMode.isImmediateDispatch(finalOrder.getFulfillmentMode())
                        && (finalNew == OrderStatus.CREATED || finalNew == OrderStatus.CONFIRMED)
                        && finalOld != finalNew) {
                    createAndSendDeliveryEvent(finalOrder);
                }
            } catch (Exception e) {
                log.warn("Ops status fan-out failed for {}: {}", orderId, e.getMessage());
            }
        }, "ops-status-kafka-" + orderId);
        fanout.setDaemon(true);
        fanout.start();

        return updatedOrder;
    }

    /**
     * After payment success for grocery / launch-proxy orders, open the marketplace
     * without waiting for a restaurant READY_FOR_PICKUP transition.
     */
    public void dispatchImmediateIfNeeded(Order order) {
        if (order != null && FulfillmentMode.isImmediateDispatch(order.getFulfillmentMode())) {
            log.info("Dispatching {} order {} for marketplace offers",
                    order.getFulfillmentMode(), order.getOrderId());
            createAndSendDeliveryEvent(order);
        }
    }

    /** @deprecated use {@link #dispatchImmediateIfNeeded(Order)} */
    @Deprecated
    public void dispatchDriverShopsIfNeeded(Order order) {
        dispatchImmediateIfNeeded(order);
    }

    private void applyFulfillmentSnapshot(Order order, Map<String, Object> storeInfo) {
        String merchantType = null;
        String fulfillmentMode = null;
        String storeStatus = null;
        if (storeInfo != null) {
            if (storeInfo.get("merchantType") != null) {
                merchantType = String.valueOf(storeInfo.get("merchantType"));
            }
            if (storeInfo.get("fulfillmentMode") != null) {
                fulfillmentMode = String.valueOf(storeInfo.get("fulfillmentMode"));
            }
            if (storeInfo.get("status") != null) {
                storeStatus = String.valueOf(storeInfo.get("status"));
            }
        }
        if (order.getMerchantType() != null && !order.getMerchantType().isBlank()) {
            merchantType = order.getMerchantType();
        }
        if (order.getFulfillmentMode() != null && !order.getFulfillmentMode().isBlank()) {
            fulfillmentMode = order.getFulfillmentMode();
        }

        merchantType = normalizeMerchantType(merchantType);
        fulfillmentMode = defaultFulfillmentMode(merchantType, fulfillmentMode, storeStatus);

        order.setMerchantType(merchantType);
        order.setFulfillmentMode(fulfillmentMode);

        if (order.getCustomerSubstitutionPreference() == null
                || order.getCustomerSubstitutionPreference().isBlank()) {
            order.setCustomerSubstitutionPreference("BEST_MATCH");
        }

        boolean requiresBag = Boolean.TRUE.equals(order.getRequiresIsothermalBag());
        if (order.getItems() != null) {
            for (OrderItem item : order.getItems()) {
                if (item.getPickStatus() == null || item.getPickStatus().isBlank()) {
                    item.setPickStatus(PickStatus.PENDING);
                }
                if (TemperatureClass.requiresColdChain(item.getTemperatureClass())) {
                    requiresBag = true;
                }
            }
        }
        if (order.getRequiresIsothermalBag() == null) {
            order.setRequiresIsothermalBag(requiresBag);
        }
    }

    private static String normalizeMerchantType(String raw) {
        if (raw == null || raw.isBlank()) {
            return "MERCHANT_TYPE_RESTAURANT";
        }
        String v = raw.trim().toUpperCase();
        return switch (v) {
            case "RESTAURANT", "MERCHANT_TYPE_RESTAURANT", "MERCHANT_TYPE_REGULAR", "REGULAR" ->
                    "MERCHANT_TYPE_RESTAURANT";
            case "GROCERY", "MERCHANT_TYPE_GROCERY" -> "MERCHANT_TYPE_GROCERY";
            case "CONVENIENCE", "MERCHANT_TYPE_CONVENIENCE" -> "MERCHANT_TYPE_CONVENIENCE";
            case "SPECIALTY_FOOD", "MERCHANT_TYPE_SPECIALTY_FOOD", "SPECIALTY" ->
                    "MERCHANT_TYPE_SPECIALTY_FOOD";
            default -> v.startsWith("MERCHANT_TYPE_") ? v : "MERCHANT_TYPE_RESTAURANT";
        };
    }

    private static String defaultFulfillmentMode(String merchantType, String explicit) {
        return defaultFulfillmentMode(merchantType, explicit, null);
    }

    private static String defaultFulfillmentMode(String merchantType, String explicit, String storeStatus) {
        return FulfillmentMode.resolve(merchantType, explicit, storeStatus);
    }

    /**
     * Assigns a 4-digit delivery PIN once. Never regenerates if already set.
     * Customer shows this PIN; driver must submit the matching value at drop-off.
     */
    public static void ensureDeliveryPin(Order order) {
        if (order == null) {
            return;
        }
        String existing = order.getDeliveryPin();
        if (existing != null && !existing.isBlank()) {
            return;
        }
        int pin = DELIVERY_PIN_RANDOM.nextInt(10_000);
        order.setDeliveryPin(DeliveryPinAttributeConverter.canonicalize(String.format("%04d", pin)));
    }

    /**
     * Backfills a PIN on legacy orders with a conditional UpdateItem only.
     * Never putItem the full order on GET — that races with driver accept and
     * can revert status to CONFIRMED and mint a second PIN.
     */
    private Order ensureDeliveryPinPersisted(Order order) {
        if (order == null) {
            return null;
        }
        String existing = order.getDeliveryPin();
        if (existing != null && !existing.isBlank()) {
            return order;
        }
        ensureDeliveryPin(order);
        String generated = order.getDeliveryPin();
        if (generated == null || generated.isBlank() || order.getOrderId() == null) {
            return order;
        }
        String persisted = orderRepository.assignDeliveryPinIfAbsent(order.getOrderId(), generated);
        if (persisted == null || persisted.isBlank()) {
            persisted = generated;
        }
        order.setDeliveryPin(DeliveryPinAttributeConverter.canonicalize(persisted));
        return order;
    }
}