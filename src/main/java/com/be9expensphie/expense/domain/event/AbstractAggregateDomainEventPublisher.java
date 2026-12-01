package com.be9expensphie.expense.domain.event;

import java.util.List;
import java.util.function.Function;

/*
 * Publishes one aggregate type's domain events.
 *
 * Guarantees that events are published CORRECTLY: only events of the right
 * type for this aggregate, and only once the aggregate has an id. It does NOT
 * guarantee that they are published at all -- a caller can still drop what an
 * aggregate method returned. That is covered by the aggregate returning its
 * events and by the service-level tests.
 *
 * What an event turns into, and where it goes, is the subclass's business.
 * This class knows nothing about Kafka or the outbox.
 */
public abstract class AbstractAggregateDomainEventPublisher<A, E> {

    private final Class<A> aggregateType;
    private final Function<A, ?> idSupplier;

    protected AbstractAggregateDomainEventPublisher(Class<A> aggregateType, Function<A, ?> idSupplier) {
        this.aggregateType = aggregateType;
        this.idSupplier = idSupplier;
    }

    public final void publish(A aggregate, List<? extends E> events) {
        if (events.isEmpty()) {
            return;
        }
        Object id = idSupplier.apply(aggregate);
        if (id == null) {
            /*
             * Called before save(): the events would leave tied to no
             * aggregate, and consumers would see a null id.
             */
            throw new IllegalStateException(
                    aggregateType.getSimpleName() + " has no id yet; publish after save()");
        }
        for (E event : events) {
            handle(aggregate, id, event);
        }
    }

    protected abstract void handle(A aggregate, Object aggregateId, E event);
}
