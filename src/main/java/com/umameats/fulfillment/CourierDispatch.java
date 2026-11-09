package com.umameats.fulfillment;

import com.umameats.model.CourierJob;
import com.umameats.model.DeliveryAddress;
import com.umameats.model.FulfillmentMode;
import com.umameats.model.Order;
import com.umameats.model.OrderItem;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The only type {@code OrderService} asks. Flag off, grocery, proxy, or an
 * UmaMeats driver already on the ticket: leave the marketplace path alone.
 */
@Slf4j
@Service
public class CourierDispatch {

    private final FulfillmentProperties properties;
    private final List<FulfillmentProvider> providers;

    public CourierDispatch(FulfillmentProperties properties, List<FulfillmentProvider> providers) {
        this.properties = properties;
        this.providers = providers;
    }

    public boolean eligible(Order order) {
        if (!properties.isEnabled() || order == null) {
            return false;
        }
        if (!FulfillmentMode.MERCHANT_PREPARES.equals(order.getFulfillmentMode())) {
            return false;
        }
        return !present(order.getDriverId());
    }

    public DispatchOutcome dispatch(Order order, StorePickup pickup) {
        if (!eligible(order)) {
            return DispatchOutcome.marketplace();
        }
        CourierJob existing = order.getCourierJob();
        if (existing != null && present(existing.getProviderDeliveryId())) {
            return DispatchOutcome.external(existing);
        }
        CreateDeliveryRequest request = request(order, pickup);
        for (FulfillmentProvider provider : providers) {
            if (!provider.configured()) {
                continue;
            }
            try {
                CourierDelivery delivery = provider.create(request);
                if (delivery.providerDeliveryId() == null || delivery.providerDeliveryId().isBlank()) {
                    throw new CourierProviderException(provider.id() + " returned no delivery id");
                }
                return DispatchOutcome.external(jobFrom(order, delivery, 1));
            } catch (RuntimeException e) {
                log.warn("Courier {} failed for order {}: {}", provider.id(), order.getOrderId(), e.getMessage());
            }
        }
        return DispatchOutcome.marketplace();
    }

    /**
     * One attempt at the next configured provider after Uber or DoorDash cancels.
     * Empty means the kitchen still has the order and no courier is assigned.
     */
    public Optional<CourierJob> failover(Order order, StorePickup pickup) {
        if (!properties.isEnabled() || order == null || order.getCourierJob() == null) {
            return Optional.empty();
        }
        int attempt = order.getCourierJob().getAttempt() == null ? 1 : order.getCourierJob().getAttempt();
        if (attempt >= 2 || !present(order.getCourierJob().getProvider())) {
            return Optional.empty();
        }
        ProviderId current;
        try {
            current = ProviderId.valueOf(order.getCourierJob().getProvider());
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        boolean seenCurrent = false;
        CreateDeliveryRequest request = request(order, pickup);
        for (FulfillmentProvider provider : providers) {
            if (!seenCurrent) {
                if (provider.id() == current) {
                    seenCurrent = true;
                }
                continue;
            }
            if (!provider.configured()) {
                continue;
            }
            try {
                return Optional.of(jobFrom(order, provider.create(request), 2));
            } catch (RuntimeException e) {
                log.warn("Courier failover {} failed for order {}: {}", provider.id(), order.getOrderId(), e.getMessage());
            }
        }
        return Optional.empty();
    }

    private static CourierJob jobFrom(Order order, CourierDelivery delivery, int attempt) {
        CourierJob job = new CourierJob();
        job.setProvider(delivery.provider().name());
        job.setState("CREATED");
        job.setQuoteId(delivery.quoteId());
        job.setQuoteFeeCents(delivery.feeCents());
        job.setQuoteExpiresAt(delivery.quoteExpiresAt());
        job.setChargedDeliveryFeeCents(order.getCustomerDeliveryFee());
        job.setTipCents(order.getTip());
        job.setProviderDeliveryId(delivery.providerDeliveryId());
        job.setProviderFeeCents(delivery.feeCents());
        job.setCourierName(delivery.courierName());
        job.setCourierPhone(delivery.courierPhone());
        job.setTrackingUrl(delivery.trackingUrl());
        job.setCreateIdempotencyKey(order.getOrderId());
        job.setAttempt(attempt);
        return job;
    }

    private static CreateDeliveryRequest request(Order order, StorePickup pickup) {
        DeliveryAddress drop = order.getDeliveryAddress();
        StorePickup from = pickup == null ? new StorePickup(null, null, null, null, null, null, null, null, null) : pickup;
        List<CreateDeliveryRequest.Item> items = new ArrayList<>();
        if (order.getItems() != null) {
            for (OrderItem item : order.getItems()) {
                int qty = item.getQuantity() == null ? 1 : item.getQuantity();
                items.add(new CreateDeliveryRequest.Item(item.getItemName(), qty));
            }
        }
        return new CreateDeliveryRequest(
                order.getOrderId(),
                from.name(),
                from.phone(),
                from.street(),
                from.city(),
                from.state(),
                from.zip(),
                from.country() == null ? "CA" : from.country(),
                from.lat() != null ? from.lat() : order.getRestaurantLat(),
                from.lng() != null ? from.lng() : order.getRestaurantLng(),
                drop == null ? null : drop.getFullName(),
                drop == null ? null : drop.getPhone(),
                drop == null ? null : drop.getStreet(),
                drop == null ? null : drop.getApartmentUnit(),
                drop == null ? null : drop.getCity(),
                drop == null ? null : drop.getState(),
                drop == null ? null : drop.getZipCode(),
                drop == null || drop.getCountry() == null ? "CA" : drop.getCountry(),
                drop == null ? null : drop.getLatitude(),
                drop == null ? null : drop.getLongitude(),
                order.getSpecialInstructions(),
                order.getDeliveryPin(),
                order.getTip(),
                items
        );
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    public record StorePickup(
            String name,
            String phone,
            String street,
            String city,
            String state,
            String zip,
            String country,
            Double lat,
            Double lng
    ) {
    }

    public record DispatchOutcome(boolean external, CourierJob job) {
        public static DispatchOutcome marketplace() {
            return new DispatchOutcome(false, null);
        }

        public static DispatchOutcome external(CourierJob job) {
            return new DispatchOutcome(true, job);
        }
    }
}
