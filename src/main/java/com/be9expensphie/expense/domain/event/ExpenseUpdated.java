package com.be9expensphie.expense.domain.event;

import com.be9expensphie.expense.domain.Split;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/*
 * A pending expense was edited. Raised only when at least one value actually
 * changed; an edit that resubmits the current values is not an event.
 */
public record ExpenseUpdated(Long householdId, BigDecimal amount, String currency,
                             List<Split> splits, Instant occurredAt) implements ExpenseDomainEvent {

    public ExpenseUpdated {
        splits = List.copyOf(splits);
    }
}
