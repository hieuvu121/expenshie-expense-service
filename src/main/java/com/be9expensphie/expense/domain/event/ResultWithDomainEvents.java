package com.be9expensphie.expense.domain.event;

import java.util.List;

/*
 * A newly created aggregate together with the events its creation raised.
 *
 * Only factories need this. An instance method already has the aggregate --
 * it is `this` -- so it returns just its event.
 */
public record ResultWithDomainEvents<A, E>(A aggregate, List<E> events) {

    public ResultWithDomainEvents {
        events = List.copyOf(events);
    }
}
