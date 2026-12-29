package com.dnastack.ga4gh.dataconnect.controller;

import com.dnastack.audit.aspect.AuditActionUri;
import com.dnastack.audit.aspect.AuditEventCustomize;
import com.dnastack.audit.aspect.AuditIgnore;
import com.dnastack.audit.aspect.AuditIgnoreHeaders;
import com.dnastack.ga4gh.dataconnect.adapter.security.ClientSuppliedCredentialsReader;
import com.dnastack.ga4gh.dataconnect.adapter.shared.QueryJobAppenderAuditEventCustomizer;
import com.dnastack.ga4gh.dataconnect.adapter.trino.DataConnectRequest;
import com.dnastack.ga4gh.dataconnect.adapter.trino.TrinoDataConnectAdapter;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.TableApiErrorException;
import com.dnastack.ga4gh.dataconnect.model.NetworkOrigin;
import com.dnastack.ga4gh.dataconnect.model.TableData;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@RestController
@Slf4j
public class DataConnectController {

    /** The segment that separates this service's own prefix from the page Trino issued. */
    private static final String SEARCH_SEGMENT = "/search/";

    private final TrinoDataConnectAdapter trinoDataConnectAdapter;
    private final ClientSuppliedCredentialsReader clientSuppliedCredentialsReader;

    private static final RetryConfig retryConfig = RetryConfig.<TableData>custom()
        .intervalFunction(IntervalFunction.of(1)) // trino throttles us for up to 10 seconds per page request when no further results are ready
        .maxAttempts(4) // first page is always very quick; next 3 tries will take maximum 30s
        .retryOnResult(tableData ->
            tableData.getPagination() != null
            && tableData.getPagination().getNextPageUrl() != null
            && (tableData.getData() == null || tableData.getData().isEmpty()))
        .retryOnException(e -> false)
        .build();
    private static final RetryRegistry retryRegistry = RetryRegistry.of(retryConfig);

    @Autowired
    public DataConnectController(TrinoDataConnectAdapter trinoDataConnectAdapter,
                                 ClientSuppliedCredentialsReader clientSuppliedCredentialsReader) {
        this.trinoDataConnectAdapter = trinoDataConnectAdapter;
        this.clientSuppliedCredentialsReader = clientSuppliedCredentialsReader;
    }

    /**
     * <a href="https://github.com/ga4gh-discovery/data-connect/blob/develop/SPEC.md#search">Data Connect Search</a>
     *
     * <p>
     * This endpoint may cause problems for clients with connection timeouts set to less than 20 seconds.
     * It waits for the job execution for a maximum of 20 seconds before returning a response. If the job
     * is still queued after this time, it falls back to returning a response for the queued job.
     * Clients with shorter connection timeouts might experience timeouts before receiving a response.
     * </p>
     *
     *
     * @param dataConnectRequest query to be processed by Trino
     * @param request incoming HTTP request
     * @param clientSuppliedCredentials extra credentials required by Trino
     * @return TableData object which consists of data model, data or errors, pagination and query job information
     */
    @AuditActionUri("data-connect:search")
    @AuditIgnoreHeaders("GA4GH-Search-Authorization")
    @AuditEventCustomize(QueryJobAppenderAuditEventCustomizer.class)
    @PreAuthorize("@accessEvaluator.canAccessTenantResource('/search', {'data-connect:query', 'data-connect:data'}, {'data-connect:query', 'data-connect:data'})")
    @PostMapping(value = {"/search", "/tenants/{tenantId}/search"})
    public TableData search(@RequestBody DataConnectRequest dataConnectRequest,
                            HttpServletRequest request,
                            @RequestHeader(value = NetworkOrigin.HEADER, required = false) String networkOriginHeader,
                            @AuditIgnore @RequestHeader(value = "GA4GH-Search-Authorization", defaultValue = "") List<String> clientSuppliedCredentials) {

        try {
            log.debug("Request: /search");
            // Read once for the whole request: the header does not change between the attempts below.
            final Map<String, String> extraCredentials = clientSuppliedCredentialsReader.parse(clientSuppliedCredentials);
            final NetworkOrigin origin = NetworkOrigin.fromHeader(networkOriginHeader);
            final TableData tableData = trinoDataConnectAdapter
                .search(dataConnectRequest.getSqlQuery(), request, origin, extraCredentials, null);

            // Motivation for the following code is to resolve auth errors in Trino on the POST request rather than during subsequent GET requests.
            // If the Trino query job is not executed within the given limit (~16 seconds) it falls back to return current response.
            // see https://github.com/DNAstack/data-connect-trino/pull/45
            final Retry retry = retryRegistry.retry("search");
            final var pageReader = new Supplier<TableData>() {
                    TableData previousPage = tableData;
                    @Override
                    public TableData get() {
                        TableData nextSearchPage = trinoDataConnectAdapter.getNextSearchPage(
                            relayedPagePath(previousPage.getPagination().getNextPageUrl().getPath()),
                            previousPage.getQueryJob().getId(),
                            request,
                            origin,
                            extraCredentials);

                        previousPage = nextSearchPage;
                        return nextSearchPage;
                    }
                };
            boolean answered = false;
            try {
                TableData page = Retry.decorateSupplier(retry, pageReader).get();
                answered = true;
                return page;
            } finally {
                if (!answered) {
                    // The caller is answered with an error and so receives no link to the query's next page.
                    abandonIfMorePages(pageReader.previousPage, extraCredentials);
                }
            }
        } catch (Exception ex) {
            throw new TableApiErrorException(ex);
        }

    }

    @AuditActionUri("data-connect:next-page")
    @AuditIgnoreHeaders("GA4GH-Search-Authorization")
    @AuditEventCustomize(QueryJobAppenderAuditEventCustomizer.class)
    @PreAuthorize("@accessEvaluator.canAccessTenantResource('/search/', {'data-connect:query', 'data-connect:data'}, {'data-connect:query', 'data-connect:data'})")
    @GetMapping(value = {"/search/**", "/tenants/{tenantId}/search/**"})
    public TableData getNextPaginatedResponse(@RequestParam("queryJobId") String queryJobId,
                                              HttpServletRequest request,
                                              @RequestHeader(value = NetworkOrigin.HEADER, required = false) String networkOriginHeader,
                                              @AuditIgnore @RequestHeader(value = "GA4GH-Search-Authorization", defaultValue = "") List<String> clientSuppliedCredentials) {
        String page = relayedPagePath(request.getRequestURI());
        log.debug("Request: /search/** page= {}", page);
        TableData tableData;

        try {
            tableData = trinoDataConnectAdapter
                .getNextSearchPage(page, queryJobId, request, NetworkOrigin.fromHeader(networkOriginHeader), clientSuppliedCredentialsReader.parse(clientSuppliedCredentials));
        } catch (Exception ex) {
            throw new TableApiErrorException(ex);
        }

        if(log.isDebugEnabled()) {
            String tableDataLength = "NULL";
            if (tableData.getData() != null) {
                tableDataLength = String.valueOf(tableData.getData().size());
            }

            String nextURL = "NULL";
            String trinoNextURL = "NULL";
            if (tableData.getPagination() != null) {
                nextURL = (tableData.getPagination().getNextPageUrl() == null)
                          ? "null"
                          : tableData.getPagination().getNextPageUrl().toString();
                trinoNextURL = (tableData.getPagination().getTrinoNextPageUrl() == null)
                                ? "null"
                                : tableData.getPagination().getTrinoNextPageUrl().toString();
            }

            log.debug("Returning " + tableDataLength + " rows with nextURL=" + nextURL + " and trinoNextURL=" + trinoNextURL);
        }
        return tableData;
    }

    @AuditActionUri("data-connect:delete-query")
    @AuditIgnoreHeaders("GA4GH-Search-Authorization")
    @AuditEventCustomize(QueryJobAppenderAuditEventCustomizer.class)
    @PreAuthorize("@accessEvaluator.canAccessTenantResource('/search/', {'data-connect:query'}, {'data-connect:query'})")
    @DeleteMapping(value = {"/search/**", "/tenants/{tenantId}/search/**"})
    public ResponseEntity<?> deleteSearchQuery(@RequestParam("queryJobId") String queryJobId,
                                               HttpServletRequest request,
                                               @RequestHeader(value = NetworkOrigin.HEADER, required = false) String networkOriginHeader,
                                               @AuditIgnore @RequestHeader(value = "GA4GH-Search-Authorization", defaultValue = "") List<String> clientSuppliedCredentials) {
        // A request that names no page at all leaves the page empty, which the adapter rejects like any other
        // page that does not belong to this query job.
        String page = relayedPagePath(request.getRequestURI());
        log.info("Terminating query with ID: {}", queryJobId);
        try {
            trinoDataConnectAdapter.deleteQueryJob(page, queryJobId, NetworkOrigin.fromHeader(networkOriginHeader), clientSuppliedCredentialsReader.parse(clientSuppliedCredentials));
        } catch (Exception ex) {
            // TableApiErrorException carries the status ex asks for, and the error body a GET of the same page
            // would return.
            throw new TableApiErrorException(ex);
        }
        return ResponseEntity.noContent().build();
    }

    /** Releases the query of {@code lastPageRead} in Trino when that page links to a next page. */
    private void abandonIfMorePages(TableData lastPageRead, Map<String, String> extraCredentials) {
        if (lastPageRead.getPagination() == null || lastPageRead.getPagination().getNextPageUrl() == null) {
            return;
        }
        trinoDataConnectAdapter.abandonQueryJob(
            relayedPagePath(lastPageRead.getPagination().getNextPageUrl().getPath()),
            lastPageRead.getQueryJob().getId(),
            extraCredentials);
    }

    /**
     * The Trino page a {@code /search/**} path addresses, which is everything after this service's own prefix.
     * <p>
     * This skips that prefix rather than matching it, because the two kinds of path it is asked about spell the
     * prefix differently. A request URI reaches the servlet with any proxy prefix already stripped, so it carries only
     * the context path and the optional {@code /tenants/{tenantId}} segment pair. The path of a page URL this
     * service generated carries {@code X-Forwarded-Prefix} put back on, ahead of both. What the two have in
     * common is the {@code /search/} that ends the prefix and begins the page, and a Trino page holds no
     * segment of its own by that name.
     *
     * @param path an absolute path on this service, either a request URI or the path of a page URL it generated
     * @return the page path, or an empty string if the given path addresses no page
     */
    static String relayedPagePath(String path) {
        int endOfPrefix = path.lastIndexOf(SEARCH_SEGMENT);
        return endOfPrefix < 0 ? "" : path.substring(endOfPrefix + SEARCH_SEGMENT.length());
    }
}
