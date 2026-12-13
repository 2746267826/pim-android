package com.pim.app.search

import com.pim.core.contract.SearchGroupFailure
import com.pim.core.contract.SearchResult

internal fun mergeGlobalSearchGroups(
    existing: List<GlobalSearchGroupState>,
    incoming: List<GlobalSearchGroup>,
): List<GlobalSearchGroupState> {
    val incomingByDomain = incoming.associateBy { it.domain }
    val domains = buildList {
        GlobalSearchDomain.ordered.forEach { domain ->
            if (existing.any { it.domain == domain.wireValue } || incomingByDomain.containsKey(domain.wireValue)) {
                add(domain.wireValue)
            }
        }
        (existing.map { it.domain } + incoming.map { it.domain })
            .filterNot { it in this }
            .distinct()
            .sorted()
            .forEach(::add)
    }
    return domains.mapNotNull { domain ->
        val next = incomingByDomain[domain]
        val previous = existing.firstOrNull { it.domain == domain }
        when {
            next == null -> previous
            next.failure != null -> GlobalSearchGroupState(
                domain = domain,
                label = next.label,
                totalCount = next.totalCount,
                items = emptyList(),
                failure = next.failure,
            )
            else -> GlobalSearchGroupState(
                domain = domain,
                label = next.label,
                totalCount = next.totalCount,
                items = mergeSearchResults(previous?.items.orEmpty(), next.items),
                failure = null,
            )
        }
    }
}

internal fun mergeSearchResults(
    existing: List<SearchResult>,
    incoming: List<SearchResult>,
): List<SearchResult> = (existing + incoming).distinctBy { it.stableKey() }

internal fun List<GlobalSearchGroup>.toStates(): List<GlobalSearchGroupState> =
    map { group ->
        GlobalSearchGroupState(
            domain = group.domain,
            label = group.label,
            totalCount = group.totalCount,
            items = group.items,
            failure = group.failure,
        )
    }

internal fun GlobalSearchPage.toState(
    base: GlobalSearchPageState,
    append: Boolean,
): GlobalSearchPageState = base.copy(
    conditions = conditions,
    groups = if (append) mergeGlobalSearchGroups(base.groups, groups) else groups.toStates(),
    items = if (append) mergeSearchResults(base.items, items) else items,
    totalCount = totalCount,
    page = page,
    pageSize = pageSize,
    totalPages = totalPages,
    resultSetRevision = resultSetRevision,
)

internal fun GlobalSearchPageState.withDomainFailure(
    domain: String,
    failure: SearchGroupFailure,
): GlobalSearchPageState {
    val nextGroups = groups.map { group ->
        if (group.domain == domain) group.copy(items = emptyList(), failure = failure) else group
    }
    val nextTotal = nextGroups.sumOf { it.totalCount }
    return copy(
        groups = nextGroups,
        items = items.filterNot { it.domainOrDefault() == domain },
        totalCount = nextTotal,
        totalPages = if (nextTotal == 0) 0 else (nextTotal + pageSize - 1) / pageSize,
        resultSetRevision = null,
    )
}

/**
 * Replaces exactly one domain after its isolated retry. The aggregate window
 * no longer carries the server revision because the other groups still come
 * from the original partial response, so continuation stays disabled.
 */
internal fun GlobalSearchPageState.withDomainGroup(
    domain: String,
    label: String,
    domainTotalCount: Int,
    domainItems: List<SearchResult>,
    failure: SearchGroupFailure?,
): GlobalSearchPageState {
    val replacement = GlobalSearchGroupState(
        domain = domain,
        label = label,
        totalCount = domainTotalCount,
        items = if (failure == null) domainItems else emptyList(),
        failure = failure,
    )
    val nextGroups = if (groups.any { it.domain == domain }) {
        groups.map { group -> if (group.domain == domain) replacement else group }
    } else {
        groups + replacement
    }
    val remainingItems = items.filterNot { it.domainOrDefault() == domain }
    val nextItems = if (failure == null) {
        mergeSearchResults(remainingItems, domainItems)
    } else {
        remainingItems
    }
    val nextTotal = nextGroups.sumOf { it.totalCount }
    return copy(
        groups = nextGroups,
        items = nextItems,
        totalCount = nextTotal,
        totalPages = if (nextTotal == 0) 0 else (nextTotal + pageSize - 1) / pageSize,
        resultSetRevision = null,
    )
}
