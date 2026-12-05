package com.be9expensphie.expense.cache;

import com.be9expensphie.expense.domain.event.ExpenseApproved;
import com.be9expensphie.expense.enums.ExpenseStatus;
import com.be9expensphie.expense.enums.TimeRange;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/*
 * What gets evicted, called directly. Whether it runs after commit is
 * ExpenseCacheInvalidatorTransactionTest's job.
 */
class ExpenseCacheInvalidatorTest {

    private static final long HOUSEHOLD = 3L;
    private static final long OTHER_HOUSEHOLD = 4L;

    private ConcurrentMapCacheManager cacheManager;
    private ExpenseCacheInvalidator invalidator;

    @BeforeEach
    void setUp() {
        cacheManager = new ConcurrentMapCacheManager(CacheNames.EXPENSE_IN_RANGE, CacheNames.AI_SUGGESTION);
        invalidator = new ExpenseCacheInvalidator(cacheManager);
        fill(HOUSEHOLD);
        fill(OTHER_HOUSEHOLD);
    }

    /* Every key getExpenseByPeriod and the AI suggestion could have cached for the household. */
    private void fill(long household) {
        Cache ranges = cacheManager.getCache(CacheNames.EXPENSE_IN_RANGE);
        for (TimeRange range : TimeRange.values()) {
            ranges.put(ExpenseCacheInvalidator.rangeKey(household, null, range), "cached");
            for (ExpenseStatus status : ExpenseStatus.values()) {
                ranges.put(ExpenseCacheInvalidator.rangeKey(household, status, range), "cached");
            }
        }
        cacheManager.getCache(CacheNames.AI_SUGGESTION).put(String.valueOf(household), "cached");
    }

    private boolean anyCached(long household) {
        Cache ranges = cacheManager.getCache(CacheNames.EXPENSE_IN_RANGE);
        for (TimeRange range : TimeRange.values()) {
            if (ranges.get(ExpenseCacheInvalidator.rangeKey(household, null, range)) != null) {
                return true;
            }
            for (ExpenseStatus status : ExpenseStatus.values()) {
                if (ranges.get(ExpenseCacheInvalidator.rangeKey(household, status, range)) != null) {
                    return true;
                }
            }
        }
        return cacheManager.getCache(CacheNames.AI_SUGGESTION).get(String.valueOf(household)) != null;
    }

    @Test
    void evictsEveryStatusAndRangeOfTheHouseholdAndItsAiSuggestion() {
        invalidator.on(new ExpenseApproved(HOUSEHOLD, Instant.now()));

        assertThat(anyCached(HOUSEHOLD)).isFalse();
    }

    @Test
    void leavesOtherHouseholdsAlone() {
        invalidator.on(new ExpenseApproved(HOUSEHOLD, Instant.now()));

        assertThat(anyCached(OTHER_HOUSEHOLD)).isTrue();
    }

    /* Redis down after the commit: the request already succeeded and must stay that way. */
    @Test
    void aFailingCacheIsLoggedNotThrown() {
        ExpenseCacheInvalidator broken = new ExpenseCacheInvalidator(new ConcurrentMapCacheManager() {
            @Override
            public Cache getCache(String name) {
                throw new IllegalStateException("Redis unreachable");
            }
        });

        assertThatCode(() -> broken.on(new ExpenseApproved(HOUSEHOLD, Instant.now())))
                .doesNotThrowAnyException();
    }
}
