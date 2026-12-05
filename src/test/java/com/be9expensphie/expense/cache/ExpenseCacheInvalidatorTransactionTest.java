package com.be9expensphie.expense.cache;

import com.be9expensphie.expense.domain.event.ExpenseApproved;
import com.be9expensphie.expense.domain.event.ExpenseReversed;
import com.be9expensphie.expense.enums.ExpenseStatus;
import com.be9expensphie.expense.enums.TimeRange;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/*
 * The point of the listener: eviction happens after commit, and only after
 * commit. The old in-transaction eviction let a concurrent read reload the old
 * row, and evicted for changes that then rolled back.
 *
 * A real Spring context, because @TransactionalEventListener is wired by the
 * container and held by transaction synchronization; neither exists in a
 * plain unit test. The transaction manager touches no database -- the
 * synchronization it inherits is all this needs.
 */
@SpringJUnitConfig(ExpenseCacheInvalidatorTransactionTest.Config.class)
class ExpenseCacheInvalidatorTransactionTest {

    private static final long HOUSEHOLD = 3L;
    private static final String KEY =
            ExpenseCacheInvalidator.rangeKey(HOUSEHOLD, ExpenseStatus.APPROVED, TimeRange.MONTHLY);

    /*
     * @EnableTransactionManagement registers the factory that turns
     * @TransactionalEventListener into a listener held until commit. Spring
     * Boot enables it in the application; this minimal context must ask.
     */
    @Configuration
    @EnableTransactionManagement
    @Import(ExpenseCacheInvalidator.class)
    static class Config {
        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager(CacheNames.EXPENSE_IN_RANGE, CacheNames.AI_SUGGESTION);
        }

        @Bean
        PlatformTransactionManager transactionManager() {
            return new AbstractPlatformTransactionManager() {
                @Override
                protected Object doGetTransaction() {
                    return new Object();
                }

                @Override
                protected void doBegin(Object transaction, TransactionDefinition definition) {
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) {
                }
            };
        }
    }

    @Autowired private ApplicationEventPublisher events;
    @Autowired private CacheManager cacheManager;
    @Autowired private PlatformTransactionManager transactionManager;

    private Cache ranges;
    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        ranges = cacheManager.getCache(CacheNames.EXPENSE_IN_RANGE);
        ranges.put(KEY, "cached");
        tx = new TransactionTemplate(transactionManager);
    }

    @Test
    void nothingIsEvictedUntilTheTransactionCommits() {
        tx.executeWithoutResult(status -> {
            events.publishEvent(new ExpenseApproved(HOUSEHOLD, Instant.now()));
            assertThat(ranges.get(KEY)).as("still cached inside the transaction").isNotNull();
        });

        assertThat(ranges.get(KEY)).as("evicted after commit").isNull();
    }

    /* A reversal step evicts like any other change; the saga no longer needs its own call. */
    @Test
    void aReversalStepEvictsToo() {
        tx.executeWithoutResult(status -> events.publishEvent(new ExpenseReversed(HOUSEHOLD, Instant.now())));

        assertThat(ranges.get(KEY)).isNull();
    }

    @Test
    void aRolledBackChangeEvictsNothing() {
        tx.executeWithoutResult(status -> {
            events.publishEvent(new ExpenseApproved(HOUSEHOLD, Instant.now()));
            status.setRollbackOnly();
        });

        assertThat(ranges.get(KEY)).isNotNull();
    }

    /*
     * The documented caveat: with no transaction the listener is skipped.
     * Every publish today comes from a @Transactional method; this pins what
     * happens to one that does not.
     */
    @Test
    void withoutATransactionTheListenerDoesNotRun() {
        events.publishEvent(new ExpenseApproved(HOUSEHOLD, Instant.now()));

        assertThat(ranges.get(KEY)).isNotNull();
    }
}
