package com.be9expensphie.expense.domain;

import java.math.BigDecimal;

/*
 * One member's share of an expense, as a value.
 *
 * Lives outside ExpenseEntity because the domain events carry it too, and the
 * event package must not depend on the JPA entity. ExpenseSplitDetailsEntity is
 * the persisted form; this is what crosses method and event boundaries.
 */
public record Split(Long memberId, BigDecimal amount) {
}
