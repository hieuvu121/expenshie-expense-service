package com.be9expensphie.expense.domain.event;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/*
 * The base publisher's only rules: nothing to publish is a no-op, and an
 * aggregate without an id -- one not yet saved -- is refused before any event
 * reaches the subclass.
 */
class AbstractAggregateDomainEventPublisherTest {

    private record Thing(Long id) {}

    private static class Recording extends AbstractAggregateDomainEventPublisher<Thing, String> {
        final List<String> handled = new ArrayList<>();

        Recording() {
            super(Thing.class, Thing::id);
        }

        @Override
        protected void handle(Thing aggregate, Object aggregateId, String event) {
            handled.add(aggregateId + ":" + event);
        }
    }

    @Test
    void handsEveryEventToTheSubclassInOrderWithTheId() {
        Recording publisher = new Recording();

        publisher.publish(new Thing(42L), List.of("a", "b"));

        assertThat(publisher.handled).containsExactly("42:a", "42:b");
    }

    @Test
    void refusesAnUnsavedAggregate() {
        Recording publisher = new Recording();

        assertThatThrownBy(() -> publisher.publish(new Thing(null), List.of("a")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Thing has no id yet");
        assertThat(publisher.handled).isEmpty();
    }

    /* An edit that changed nothing yields no events; that must not trip the id check. */
    @Test
    void noEventsIsANoOpEvenWithoutAnId() {
        Recording publisher = new Recording();

        publisher.publish(new Thing(null), List.of());

        assertThat(publisher.handled).isEmpty();
    }
}
