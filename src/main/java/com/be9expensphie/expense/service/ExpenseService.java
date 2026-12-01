package com.be9expensphie.expense.service;

import com.be9expensphie.expense.dto.CursorDTO;
import com.be9expensphie.expense.dto.ExpenseDTO.CreateExpenseRequestDTO;
import com.be9expensphie.expense.dto.ExpenseDTO.CreateExpenseResponseDTO;
import com.be9expensphie.expense.dto.SplitDTO.SplitRequestDTO;
import com.be9expensphie.expense.domain.Split;
import com.be9expensphie.expense.entity.ExpenseEntity;
import com.be9expensphie.expense.entity.HouseholdMemberSummary;
import com.be9expensphie.expense.enums.ExpenseStatus;
import com.be9expensphie.common.enums.HouseholdRole;
import com.be9expensphie.expense.enums.TimeRange;
import com.be9expensphie.expense.domain.event.ExpenseApproved;
import com.be9expensphie.expense.domain.event.ExpenseDomainEvent;
import com.be9expensphie.expense.domain.event.ExpenseRejected;
import com.be9expensphie.expense.domain.event.ExpenseUpdated;
import com.be9expensphie.expense.domain.event.ResultWithDomainEvents;
import com.be9expensphie.expense.producer.ExpenseDomainEventPublisher;
import com.be9expensphie.expense.repository.ExpenseRepository;
import com.be9expensphie.expense.repository.HouseholdMemberSummaryRepository;
import com.be9expensphie.expense.validation.ExpenseValidation;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ExpenseService {

    private final ExpenseRepository expenseRepo;
    private final HouseholdMemberSummaryRepository householdMemberSummaryRepo;
    private final ExpenseValidation expenseValidation;
    private final CacheManager cacheManager;
    /*
     * Writes to the outbox inside the caller's transaction, never to Kafka
     * directly: a rollback after the write -- a Redis eviction failing in
     * acceptExpense, say -- must take the events with it, or settlement-service
     * ends up holding debt for an approval that never happened.
     */
    private final ExpenseDomainEventPublisher eventPublisher;
    private final HouseholdMembershipCache membershipCache;

    private static final String AI_SUGGESTION = "ai_suggestion";
    private static final String EXPENSE_IN_RANGE = "expense_in_range";

    @Transactional
    public CreateExpenseResponseDTO createExpense(Long householdId, CreateExpenseRequestDTO createRequest, Long userId) {
        HouseholdMemberSummary member = householdMemberSummaryRepo.findByUserIdAndHouseholdIdAndRemovedAtIsNull(userId, householdId)
                .orElseThrow(() -> new RuntimeException("User is not in this household"));

        HouseholdMemberSummary admin = householdMemberSummaryRepo.findByHouseholdIdAndRoleAndRemovedAtIsNull(householdId, HouseholdRole.ROLE_ADMIN)
                .orElseThrow(() -> new RuntimeException("No admin found for household"));

        expenseValidation.validateExpense(createRequest, householdId);

        List<Split> splits = createRequest.getSplits() == null
                ? null : toSplits(createRequest.getSplits());

        ResultWithDomainEvents<ExpenseEntity, ExpenseDomainEvent> created = ExpenseEntity.createExpense(
                householdId, createRequest.getAmount(), createRequest.getCurrency(),
                createRequest.getDate(), createRequest.getCategory(), createRequest.getDescription(),
                createRequest.getMethod(), splits,
                member.getMemberId(), admin.getMemberId(),
                member.getRole() == HouseholdRole.ROLE_ADMIN);

        /*
         * Saved first, published second: the id is IDENTITY-generated, and the
         * publisher refuses an expense without one.
         *
         * An admin's own expense comes back with ExpenseApproved as well as
         * ExpenseCreated. settlement-service reacts solely to EXPENSE_APPROVED,
         * so a born-approved expense that announced only its creation produced
         * no debt at all; the aggregate now raises the approval itself.
         */
        ExpenseEntity savedExpense = expenseRepo.save(created.aggregate());
        eventPublisher.publish(savedExpense, created.events());

        evictExpenseInRangeCaches(householdId, savedExpense.getStatus());
        evictCacheForAiSuggestion(householdId);
        return toDTO(savedExpense);
    }

    // The page is projected straight into the DTO by the repository, so no
    // ExpenseEntity is loaded and the creator name comes back in the same
    // statement — see ExpenseRepository.findPage.
    //
    // The transaction stays: it keeps the membership check and the page on one
    // pooled connection. Without it each would acquire its own.
    /* Null-safe per element: a null split is the aggregate's to reject, with its own message. */
    private static List<Split> toSplits(List<SplitRequestDTO> splits) {
        return splits.stream()
                .map(s -> s == null ? null : new Split(s.getMemberId(), s.getAmount()))
                .toList();
    }

    @Transactional(readOnly = true)
    public CursorDTO<CreateExpenseResponseDTO> getExpense(Long householdId, ExpenseStatus status, int limit, Long cursor, Long userId) {
        membershipCache.requireMember(userId, householdId);

        /*
         * limit + 1 is the has-more probe: fetch one past the page, and if it
         * comes back there is another page. The extra row is trimmed below.
         *
         * No Pageable any more - the queries are native so they can carry a
         * FORCE INDEX, and they take the limit directly rather than letting
         * Spring Data append its own LIMIT around the hinted SQL.
         */
        int fetch = limit + 1;
        long from = cursor != null ? cursor : Long.MAX_VALUE;

        List<CreateExpenseResponseDTO> rows = (status == null)
                ? expenseRepo.findPage(householdId, from, fetch)
                : expenseRepo.findPageByStatus(householdId, status, from, fetch);

        boolean hasMore = rows.size() > limit;
        if (hasMore) {
            rows = rows.subList(0, limit);
        }

        Long nextCursor = rows.isEmpty() ? null : rows.get(rows.size() - 1).getId();

        return CursorDTO.<CreateExpenseResponseDTO>builder()
                .hasMore(hasMore)
                .nextCursor(nextCursor)
                .data(rows)
                .build();
    }

    // Without a transaction the two statements below each opened and committed
    // their own, so a single-expense read cost two transactions.
    @Transactional(readOnly = true)
    public CreateExpenseResponseDTO getSingleExpense(Long householdId, Long expenseId, Long userId) {
        membershipCache.requireMember(userId, householdId);

        return expenseRepo.findDtoByIdAndHouseholdId(expenseId, householdId)
                .orElseThrow(() -> new RuntimeException("Expense not found"));
    }

    @Transactional
    public CreateExpenseResponseDTO updateExpense(Long householdId, Long expenseId, CreateExpenseRequestDTO request, Long userId) {
        checkAdmin(householdId, userId);

        ExpenseEntity expense = expenseRepo.findByIdAndHouseholdId(expenseId, householdId)
                .orElseThrow(() -> new RuntimeException("Expense not found"));

        /* Only new splits name members, and only members need the repository. */
        if (request.getSplits() != null && !request.getSplits().isEmpty()) {
            expenseValidation.validateExpense(request, householdId);
        }

        /* An empty split list means "keep the splits", as it did before. */
        List<Split> splits = request.getSplits() == null || request.getSplits().isEmpty()
                ? null : toSplits(request.getSplits());

        Optional<ExpenseUpdated> updated = expense.updateExpense(request.getAmount(), request.getCurrency(),
                request.getDate(), request.getCategory(), request.getDescription(), request.getMethod(), splits);

        ExpenseEntity savedExpense = expenseRepo.save(expense);
        /* Empty when the edit changed nothing; publish is then a no-op. */
        eventPublisher.publish(savedExpense, updated.stream().toList());
        evictCacheForAiSuggestion(householdId);
        return toDTO(savedExpense);
    }

    @Transactional
    public CreateExpenseResponseDTO acceptExpense(Long householdId, Long expenseId, Long userId) {
        checkAdmin(householdId, userId);

        ExpenseEntity expense = findExpense(householdId, expenseId);
        ExpenseApproved approved = expense.approve();
        expenseRepo.save(expense);
        eventPublisher.publish(expense, List.of(approved));

        evictCacheForAiSuggestion(householdId);
        evictExpenseInRangeCaches(householdId, ExpenseStatus.PENDING);
        evictExpenseInRangeCaches(householdId, ExpenseStatus.APPROVED);

        return toDTO(expense);
    }

    @Transactional
    public void rejectExpense(Long householdId, Long expenseId, Long userId) {
        checkAdmin(householdId, userId);

        ExpenseEntity expense = findExpense(householdId, expenseId);
        ExpenseRejected rejected = expense.reject();
        expenseRepo.save(expense);
        eventPublisher.publish(expense, List.of(rejected));

        evictExpenseInRangeCaches(householdId, ExpenseStatus.PENDING);
        evictExpenseInRangeCaches(householdId, ExpenseStatus.REJECTED);
        evictCacheForAiSuggestion(householdId);
    }

    @Cacheable(key = "#householdId + ':' + #status + ':' + #range", cacheNames = EXPENSE_IN_RANGE)
    @Transactional(readOnly = true)
    public List<CreateExpenseResponseDTO> getExpenseByPeriod(ExpenseStatus status, Long householdId, TimeRange range) {
        LocalDate now = LocalDate.now();
        LocalDate start;
        LocalDate end;

        switch (range) {
            case DAILY:
                start = now.with(DayOfWeek.MONDAY);
                end = start.plusWeeks(1);
                break;
            case WEEKLY:
                start = now.minusWeeks(8).with(DayOfWeek.MONDAY);
                end = now.plusDays(1);
                break;
            case MONTHLY:
                start = now.withDayOfMonth(1);
                end = start.plusMonths(1);
                break;
            default:
                throw new RuntimeException("Invalid range of time");
        }

        return toDTOs(expenseRepo.findExpenseInRange(householdId, status, start, end));
    }

    @Transactional(readOnly = true)
    public List<CreateExpenseResponseDTO> getExpenseLastMonth(Long householdId) {
        return toDTOs(expenseRepo.findExpenseInLastMonth(householdId));
    }

    /**
     * Maps a list with every creator name resolved in one query.
     *
     * The per-row toDTO() overload issues findById() for each expense. On the
     * paged endpoint that was a 10-row N+1; here the queries are unpaginated,
     * so a household with a month of expenses paid one round trip per row —
     * and, before these methods had a transaction, one transaction per row too.
     */
    // MUST return a mutable ArrayList, not Stream.toList() or List.of().
    //
    // getExpenseByPeriod is @Cacheable into Redis, and RedisConfig calls
    // activateDefaultTyping(..., NON_FINAL, ...) — Jackson writes a type id
    // only for non-final types. ArrayList is non-final and serializes as
    // ["java.util.ArrayList", [...]]; the immutable classes behind
    // Stream.toList() and List.of() are final, so they serialize as a bare
    // [...] with no type id. The write succeeds either way, but the read
    // fails: GenericJackson2JsonRedisSerializer deserializes to Object and
    // demands the type id, giving "Unexpected token (START_OBJECT), expected
    // VALUE_STRING". First call after an eviction works, every cache hit 400s.
    //
    // Verified by A/B: switching this to Stream.toList() reproduces it.
    private List<CreateExpenseResponseDTO> toDTOs(List<ExpenseEntity> expenses) {
        if (expenses.isEmpty()) return new ArrayList<>();
        Set<Long> creatorIds = expenses.stream()
                .map(ExpenseEntity::getCreatedByMemberId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> names = creatorIds.isEmpty()
                ? Map.of()
                : householdMemberSummaryRepo.findAllById(creatorIds).stream()
                        .collect(Collectors.toMap(HouseholdMemberSummary::getMemberId,
                                                  HouseholdMemberSummary::getFullName));
        return expenses.stream().map(e -> toDTO(e, names))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    public ExpenseEntity findExpense(Long householdId, Long expenseId) {
        return expenseRepo.findByIdAndHouseholdId(expenseId, householdId)
                .orElseThrow(() -> new RuntimeException("No expense found"));
    }

    /** Single-entity path, for callers that already hold exactly one expense. */
    private CreateExpenseResponseDTO toDTO(ExpenseEntity expense) {
        String createdBy = householdMemberSummaryRepo.findById(expense.getCreatedByMemberId())
                .map(HouseholdMemberSummary::getFullName)
                .orElse("Unknown");
        return build(expense, createdBy);
    }

    /** Page path — names are pre-resolved in one query by creatorNamesFor(). */
    private CreateExpenseResponseDTO toDTO(ExpenseEntity expense, Map<Long, String> creatorNames) {
        return build(expense, creatorNames.getOrDefault(expense.getCreatedByMemberId(), "Unknown"));
    }

    private CreateExpenseResponseDTO build(ExpenseEntity expense, String createdBy) {
        return CreateExpenseResponseDTO.builder()
                .id(expense.getId())
                .amount(expense.getAmount())
                .category(expense.getCategory())
                .description(expense.getDescription())
                .status(expense.getStatus())
                .date(expense.getDate())
                .method(expense.getMethod())
                .currency(expense.getCurrency())
                .createdBy(createdBy)
                .build();
    }

    /* Package-private so ExpenseReversalService can reuse it. */
    void checkAdmin(Long householdId, Long userId) {
        HouseholdMemberSummary member = householdMemberSummaryRepo.findByUserIdAndHouseholdIdAndRemovedAtIsNull(userId, householdId)
                .orElseThrow(() -> new RuntimeException("Not a member of this household"));
        if (member.getRole() != HouseholdRole.ROLE_ADMIN) {
            throw new RuntimeException("Only admin can perform this action");
        }
    }

    private void evictCacheForAiSuggestion(Long householdId) {
        Cache cache = cacheManager.getCache(AI_SUGGESTION);
        if (cache != null) cache.evict(String.valueOf(householdId));
    }

    private void evictExpenseInRangeCaches(Long householdId, ExpenseStatus changedStatus) {
        Cache cache = cacheManager.getCache(EXPENSE_IN_RANGE);
        if (cache == null) return;
        for (TimeRange range : TimeRange.values()) {
            cache.evict(householdId + ":" + changedStatus + ":" + range);
            cache.evict(householdId + ":" + null + ":" + range);
        }
    }
}
