package com.be9expensphie.expense.domain.event;

import com.be9expensphie.expense.domain.Split;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/* A new expense exists. Its status is decided separately: see ExpenseApproved. */
public record ExpenseCreated(Long householdId, Long createdByMemberId,
                             BigDecimal amount, String currency, List<Split> splits,
                             Instant occurredAt) implements ExpenseDomainEvent {

    public ExpenseCreated {
        splits = List.copyOf(splits);
    }
}
