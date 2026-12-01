package com.be9expensphie.expense.service;

import com.be9expensphie.common.enums.HouseholdRole;
import com.be9expensphie.common.event.DomainEvent;
import com.be9expensphie.common.event.ExpenseEvent;
import com.be9expensphie.expense.dto.ExpenseDTO.CreateExpenseRequestDTO;
import com.be9expensphie.expense.entity.ExpenseFixtures;
import com.be9expensphie.expense.entity.HouseholdMemberSummary;
import com.be9expensphie.expense.enums.ExpenseStatus;
import com.be9expensphie.expense.outbox.OutboxWriter;
import com.be9expensphie.expense.producer.ExpenseDomainEventPublisher;
import com.be9expensphie.expense.repository.ExpenseRepository;
import com.be9expensphie.expense.repository.HouseholdMemberSummaryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.cache.CacheManager;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/*
 * Every state-changing command must leave its event in the outbox.
 *
 * The aggregate returns its events, but nothing forces the service to pass
 * them on -- these tests are what does. updateExpense used to publish nothing
 * at all, and no test noticed.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ExpenseStateChangeEventsTest {

    private static final long HOUSEHOLD_ID = ExpenseFixtures.HOUSEHOLD_ID;
    private static final long EXPENSE_ID = 42L;
    private static final long ADMIN_USER = 7L;

    @Mock private ExpenseRepository expenseRepo;
    @Mock private HouseholdMemberSummaryRepository membershipRepo;
    @Mock private CacheManager cacheManager;

    private final List<DomainEvent> written = new ArrayList<>();
    private ExpenseService service;

    @BeforeEach
    void setUp() {
        OutboxWriter outbox = new OutboxWriter(null, null) {
            @Override
            public void write(String topic, String aggregateId, DomainEvent event) {
                if (topic.equals("expense-events")) {
                    written.add(event);
                }
            }
        };
        service = new ExpenseService(expenseRepo, membershipRepo, null, cacheManager,
                new ExpenseDomainEventPublisher(outbox), null);

        when(membershipRepo.findByUserIdAndHouseholdIdAndRemovedAtIsNull(ADMIN_USER, HOUSEHOLD_ID))
                .thenReturn(Optional.of(HouseholdMemberSummary.builder()
                        .memberId(ExpenseFixtures.ADMIN_ID).householdId(HOUSEHOLD_ID).userId(ADMIN_USER)
                        .fullName("Admin").role(HouseholdRole.ROLE_ADMIN).build()));
        when(expenseRepo.findByIdAndHouseholdId(EXPENSE_ID, HOUSEHOLD_ID))
                .thenReturn(Optional.of(ExpenseFixtures.expense(EXPENSE_ID, ExpenseStatus.PENDING)));
        when(expenseRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private List<String> eventTypes() {
        return written.stream().map(e -> ((ExpenseEvent) e).getEventType()).toList();
    }

    @Test
    void acceptingPublishesApproved() {
        service.acceptExpense(HOUSEHOLD_ID, EXPENSE_ID, ADMIN_USER);

        assertThat(eventTypes()).containsExactly("EXPENSE_APPROVED");
    }

    @Test
    void rejectingPublishesRejected() {
        service.rejectExpense(HOUSEHOLD_ID, EXPENSE_ID, ADMIN_USER);

        assertThat(eventTypes()).containsExactly("EXPENSE_REJECTED");
    }

    @Test
    void anEditThatChangesSomethingPublishesUpdated() {
        service.updateExpense(HOUSEHOLD_ID, EXPENSE_ID,
                CreateExpenseRequestDTO.builder().category("Groceries").build(), ADMIN_USER);

        assertThat(eventTypes()).containsExactly("EXPENSE_UPDATED");
    }

    @Test
    void anEditThatChangesNothingPublishesNothing() {
        service.updateExpense(HOUSEHOLD_ID, EXPENSE_ID,
                CreateExpenseRequestDTO.builder().amount(new BigDecimal("100.0")).build(), ADMIN_USER);

        assertThat(written).isEmpty();
    }
}
