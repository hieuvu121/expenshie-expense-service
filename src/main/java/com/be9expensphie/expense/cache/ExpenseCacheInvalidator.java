package com.be9expensphie.expense.cache;

import com.be9expensphie.expense.domain.event.ExpenseDomainEvent;
import com.be9expensphie.expense.enums.ExpenseStatus;
import com.be9expensphie.expense.enums.TimeRange;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/*
 * Evicts the expense read caches once a change to an expense has committed.
 *
 * Replaces the evict calls ExpenseService made by hand, which had three
 * problems. They ran inside the transaction, so a read landing between the
 * eviction and the commit reloaded the old row into the cache for the full
 * TTL. A Redis failure while evicting threw inside that transaction and
 * rolled the change itself back. And they were easy to forget: updateExpense
 * never evicted expense_in_range, and the reversal saga evicted nothing.
 *
 * Driven by ExpenseDomainEvent, so every status change the aggregate can make
 * -- reversal steps included -- evicts, with nothing for a service to forget.
 * A rolled-back change never reaches this listener, which is right: nothing
 * changed, so nothing is stale.
 *
 * Evicts every status and range of the household instead of working out which
 * ones moved: around twenty keys, cheaper than getting it wrong, and the
 * events do not need to carry the previous status.
 *
 * AFTER_COMMIT listeners do not run when there is no transaction. Every
 * publish today comes from a @Transactional service method; a caller without
 * one would publish its outbox rows and silently skip this.
 *
 * In-process only. expense_in_range and ai_suggestion live in Redis, shared by
 * every replica, so one eviction covers them all. Another service caching
 * expense data would evict from expense-events, not from here.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ExpenseCacheInvalidator {

    private final CacheManager cacheManager;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void on(ExpenseDomainEvent event) {
        evictHousehold(event.householdId());
    }

    void evictHousehold(Long householdId) {
        try {
            Cache ranges = cacheManager.getCache(CacheNames.EXPENSE_IN_RANGE);
            if (ranges != null) {
                for (TimeRange range : TimeRange.values()) {
                    /* The null-status key is getExpenseByPeriod called without a status filter. */
                    ranges.evict(rangeKey(householdId, null, range));
                    for (ExpenseStatus status : ExpenseStatus.values()) {
                        ranges.evict(rangeKey(householdId, status, range));
                    }
                }
            }
            Cache ai = cacheManager.getCache(CacheNames.AI_SUGGESTION);
            if (ai != null) {
                ai.evict(String.valueOf(householdId));
            }
        } catch (RuntimeException e) {
            /*
             * The change is already committed and cannot be undone from here.
             * A failed eviction costs stale reads until the TTL, nothing more,
             * so it is logged rather than thrown at a caller whose request
             * succeeded.
             */
            log.warn("Cache eviction failed for household {}; stale until TTL", householdId, e);
        }
    }

    /* Must match the key of ExpenseService.getExpenseByPeriod's @Cacheable. */
    static String rangeKey(Long householdId, ExpenseStatus status, TimeRange range) {
        return householdId + ":" + status + ":" + range;
    }
}
