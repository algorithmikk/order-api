package com.umameats.fulfillment;

import com.umameats.model.CourierJob;
import com.umameats.model.FulfillmentMode;
import com.umameats.model.Order;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CourierDispatchTest {

    @Test
    void flagOffKeepsTheMarketplaceEvenForAKitchenOrder() {
        FakeProvider uber = new FakeProvider(ProviderId.UBER_DIRECT, true);
        CourierDispatch dispatch = dispatch(false, uber);

        CourierDispatch.DispatchOutcome outcome = dispatch.dispatch(kitchenOrder(), pickup());

        assertFalse(outcome.external());
        assertEquals(0, uber.creates);
    }

    @Test
    void groceryAndAnAssignedDriverStayOnTheMarketplace() {
        FakeProvider uber = new FakeProvider(ProviderId.UBER_DIRECT, true);
        CourierDispatch dispatch = dispatch(true, uber);

        Order grocery = kitchenOrder();
        grocery.setFulfillmentMode(FulfillmentMode.DRIVER_SHOPS);
        assertFalse(dispatch.dispatch(grocery, pickup()).external());

        Order assigned = kitchenOrder();
        assigned.setDriverId("driver-1");
        assertFalse(dispatch.dispatch(assigned, pickup()).external());
        assertEquals(0, uber.creates);
    }

    @Test
    void enabledKitchenOrderUsesTheFirstConfiguredProvider() {
        FakeProvider uber = new FakeProvider(ProviderId.UBER_DIRECT, true);
        uber.deliveryId = "del_123";
        FakeProvider doorDash = new FakeProvider(ProviderId.DOORDASH_DRIVE, false);
        CourierDispatch dispatch = dispatch(true, uber, doorDash);

        CourierDispatch.DispatchOutcome outcome = dispatch.dispatch(kitchenOrder(), pickup());

        assertTrue(outcome.external());
        assertEquals("del_123", outcome.job().getProviderDeliveryId());
        assertEquals("UBER_DIRECT", outcome.job().getProvider());
        assertEquals(1, outcome.job().getAttempt());
        assertEquals(1, uber.creates);
        assertEquals(0, doorDash.creates);
    }

    @Test
    void providerFailureFallsThroughToTheMarketplaceWhenTheNextAdapterIsInactive() {
        FakeProvider uber = new FakeProvider(ProviderId.UBER_DIRECT, true);
        uber.failure = new CourierProviderException("sandbox down");
        FakeProvider doorDash = new FakeProvider(ProviderId.DOORDASH_DRIVE, false);
        CourierDispatch dispatch = dispatch(true, uber, doorDash);

        assertFalse(dispatch.dispatch(kitchenOrder(), pickup()).external());
        assertEquals(1, uber.creates);
    }

    @Test
    void anExistingCourierIsNotCreatedAgain() {
        FakeProvider uber = new FakeProvider(ProviderId.UBER_DIRECT, true);
        CourierDispatch dispatch = dispatch(true, uber);
        Order order = kitchenOrder();
        CourierJob job = new CourierJob();
        job.setProvider("UBER_DIRECT");
        job.setProviderDeliveryId("del_existing");
        order.setCourierJob(job);

        CourierDispatch.DispatchOutcome outcome = dispatch.dispatch(order, pickup());

        assertTrue(outcome.external());
        assertEquals("del_existing", outcome.job().getProviderDeliveryId());
        assertEquals(0, uber.creates);
    }

    @Test
    void cancelRetriesTheNextProviderOnce() {
        FakeProvider uber = new FakeProvider(ProviderId.UBER_DIRECT, true);
        FakeProvider doorDash = new FakeProvider(ProviderId.DOORDASH_DRIVE, true);
        doorDash.deliveryId = "dd_1";
        CourierDispatch dispatch = dispatch(true, uber, doorDash);
        Order order = kitchenOrder();
        CourierJob job = new CourierJob();
        job.setProvider("UBER_DIRECT");
        job.setProviderDeliveryId("del_1");
        job.setAttempt(1);
        order.setCourierJob(job);

        Optional<CourierJob> next = dispatch.failover(order, pickup());

        assertTrue(next.isPresent());
        assertEquals("dd_1", next.get().getProviderDeliveryId());
        assertEquals(2, next.get().getAttempt());
        assertEquals(0, uber.creates);
        assertEquals(1, doorDash.creates);
        assertTrue(dispatch.failover(withAttempt(order, next.get()), pickup()).isEmpty());
    }

    private static Order withAttempt(Order order, CourierJob job) {
        order.setCourierJob(job);
        return order;
    }

    private static CourierDispatch dispatch(boolean enabled, FulfillmentProvider... providers) {
        FulfillmentProperties properties = new FulfillmentProperties();
        properties.setEnabled(enabled);
        return new CourierDispatch(properties, List.of(providers));
    }

    private static Order kitchenOrder() {
        Order order = new Order();
        order.setOrderId("order-1");
        order.setFulfillmentMode(FulfillmentMode.MERCHANT_PREPARES);
        order.setTip(200L);
        order.setCustomerDeliveryFee(499L);
        return order;
    }

    private static CourierDispatch.StorePickup pickup() {
        return new CourierDispatch.StorePickup(
                "Demo Kitchen", "4165550100", "1 King St", "Toronto", "ON", "M5H1A1", "CA", 43.65, -79.38);
    }

    private static final class FakeProvider implements FulfillmentProvider {
        private final ProviderId id;
        private final boolean configured;
        private int creates;
        private String deliveryId = "del";
        private RuntimeException failure;

        private FakeProvider(ProviderId id, boolean configured) {
            this.id = id;
            this.configured = configured;
        }

        @Override
        public ProviderId id() {
            return id;
        }

        @Override
        public boolean configured() {
            return configured;
        }

        @Override
        public CourierDelivery create(CreateDeliveryRequest request) {
            creates++;
            if (failure != null) {
                throw failure;
            }
            return new CourierDelivery(id, deliveryId, "q", 999L, null, "pending", null, null, null);
        }

        @Override
        public void cancel(String providerDeliveryId) {
        }

        @Override
        public Optional<CourierUpdate> parseWebhook(String rawBody, String signature) {
            return Optional.empty();
        }
    }
}
