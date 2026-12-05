package com.be9expensphie.expense.cache;

/*
 * The expense read caches, named once.
 *
 * @Cacheable needs compile-time constants, and ExpenseCacheInvalidator has to
 * evict exactly what those annotations fill; two spellings of the same name
 * would evict nothing and say nothing.
 */
public final class CacheNames {

    public static final String EXPENSE_IN_RANGE = "expense_in_range";
    public static final String AI_SUGGESTION = "ai_suggestion";

    private CacheNames() {
    }
}
