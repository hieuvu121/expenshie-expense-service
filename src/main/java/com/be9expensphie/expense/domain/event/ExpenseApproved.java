package com.be9expensphie.expense.domain.event;

import java.time.Instant;

/*
 * The expense is approved: by an admin's review, or at birth when an admin
 * created it. Either way this is the fact settlement-service turns into debt.
 */
public record ExpenseApproved(Long householdId, Instant occurredAt) implements ExpenseDomainEvent {
}
