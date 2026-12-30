package com.dnastack.ga4gh.dataconnect.adapter.trino;

import com.dnastack.auth.cache.CachingConcurrentHashMap;
import com.dnastack.ga4gh.dataconnect.ApplicationConfig;
import com.dnastack.ga4gh.dataconnect.DataModelSupplier;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.*;
import com.dnastack.ga4gh.dataconnect.model.*;
import com.dnastack.ga4gh.dataconnect.repository.QueryJob;
import com.dnastack.ga4gh.dataconnect.repository.QueryJobDao;
import com.dnastack.tenancy.context.TenantContextAccessor;
import com.dnastack.tenancy.context.TenantId;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeType;
import com.google.common.collect.Streams;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.jdbi.v3.core.Jdbi;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collector;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

@Slf4j
@Configuration
public class TrinoDataConnectAdapter {

    /** Tracks a {@code catalog.schema} name pair. */
    public record CatalogSchema(String catalog, String schema) {

        @Override
        public String toString() {
            return catalog + "." + schema;
        }

    }

    // Matches <catalog>.<schema>.<table>: three unquoted Trino identifiers joined by dots, each restricted to the
    // characters a bare identifier can contain. This is a validation gate ahead of raw string concatenation into
    // SQL (getTableData, getTableInfo's fallback, attachCommentsToDataModel), so it must reject anything a caller
    // could use to inject SQL beyond the qualified name -- quotes, commas, parentheses, whitespace -- not just
    // sanity-check the general shape.
    private static final Pattern qualifiedNameMatcher =
        Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_-]*\\.[a-zA-Z_][a-zA-Z0-9_-]*\\.[a-zA-Z0-9_][a-zA-Z0-9_-]*$");

    /**
     * Pattern to match fully-qualified table names (catalog.schema.table) in FROM and JOIN clauses.
     * Matches unquoted identifiers that contain dots, capturing the three parts separately.
     * Does not match already-quoted identifiers.
     */
    private static final Pattern FROM_TABLE_PATTERN = Pattern.compile(
        "(?i)(FROM|JOIN)\\s+(?!\")" +   // FROM or JOIN keyword, not followed by quote
        "([a-zA-Z_][a-zA-Z0-9_-]*)\\." + // catalog (unquoted identifier, may contain hyphens)
        "([a-zA-Z_][a-zA-Z0-9_-]*)\\." + // schema (unquoted identifier, may contain hyphens)
        "([a-zA-Z0-9_][a-zA-Z0-9_-]*)"   // table (can start with digit, may contain hyphens)
    );

    /** The leading {@code /tenants/{tenantId}} of a tenant-addressed request path. */
    private static final Pattern TENANT_PATH_PREFIX = Pattern.compile("^/tenants/[^/]+");

    private final Map<String, Set<String>> trinoSchemaCache;
    private final Map<String, Set<String>> trinoCatalogCache;

    private final TrinoClient client;

    private final Jdbi jdbi;

    private final ApplicationConfig applicationConfig;

    private final List<DataModelSupplier> dataModelSuppliers;

    private final ObjectMapper objectMapper;

    private final Tracer tracer;

    private final TenantContextAccessor tenantContextAccessor;

    public TrinoDataConnectAdapter(
        TrinoClient client,
        Jdbi jdbi,
        ApplicationConfig applicationConfig,
        List<DataModelSupplier> dataModelSuppliers,
        Tracer tracer,
        TenantContextAccessor tenantContextAccessor,
        // We use CachingConcurrentHashMap to cache the schema and catalog names to increase performance
        // When paginating through the tables
        @Value("${app.caching.expire-after:PT5M}") Duration expireAfter,
        @Value("${app.caching.max-size:100}") Integer maxSize

    ) {
        this.client = client;
        this.jdbi = jdbi;
        this.applicationConfig = applicationConfig;
        this.dataModelSuppliers = dataModelSuppliers;
        this.tracer = tracer;
        this.tenantContextAccessor = tenantContextAccessor;
        this.objectMapper = new ObjectMapper()
            .configure(JsonParser.Feature.ALLOW_COMMENTS, true)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .findAndRegisterModules();
        trinoSchemaCache =  new CachingConcurrentHashMap<>(expireAfter.toMillis(), maxSize, null);
        trinoCatalogCache =  new CachingConcurrentHashMap<>(expireAfter.toMillis(), maxSize, null);
    }

    private boolean hasMore(TableData tableData) {
        return tableData.getPagination() != null && tableData.getPagination().getNextPageUrl() != null;
    }

    // Pattern to match ga4gh_type two argument function
    static final Pattern biFunctionPattern = Pattern.compile("((ga4gh_type)\\(\\s*([^,]+)\\s*,\\s*('[^']+')\\s*\\)((\\s+as)?\\s+((?!FROM\\s+)\\w*))?)",
        Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    @Getter
    static class SQLFunction {

        final String functionName;
        final List<String> args = new ArrayList<>();
        final String columnAlias;

        public SQLFunction(MatchResult matchResult) {
            this.functionName = matchResult.group(2);
            for (int i = 3; i < matchResult.groupCount() - 2; ++i) {
                this.args.add(matchResult.group(i));
            }
            this.columnAlias = matchResult.group(matchResult.groupCount());
            log.debug("Extracted function {} with alias {}", this.functionName, (columnAlias != null) ? columnAlias : "null");
        }

    }


    /**
     rewrites the query by replacing all instances of functionName(a_0, a_1) with a_argIndex
     *
     * @param query
     * @param functionName
     * @param argIndex
     * @return
     */
    private String rewriteFunctionNameIndex(String query, String functionName, int argIndex) {
        return biFunctionPattern.matcher(query)
            .replaceAll(matchResult -> {
                SQLFunction sf = new SQLFunction(matchResult);
                if (sf.getFunctionName().equals(functionName)) {
                    String col = sf.getArgs().get(argIndex);
                    String alias = sf.getColumnAlias();
                    return (alias == null) ? col : col + " as " + alias;
                }
                return matchResult.group(1); //pass function through unchanged.
            });
    }

    // Extracts all two-argument SQL functions from a query.
    private Stream<SQLFunction> parseSQLBiFunctions(String query) {
        Matcher matcher = biFunctionPattern.matcher(query);
        return matcher.results().map(SQLFunction::new);
    }

    // Given the parsed representation of the ga4gh_type function,
    // returns the type (second argument of the function), without quotes.
    // (this will be a JSON schema, or the shorthand $ref:<URL>)
    private String getGa4ghType(SQLFunction ga4ghFunction) {
        String ga4ghType = ga4ghFunction.getArgs().get(1).strip();
        if ((ga4ghType.startsWith("'") && ga4ghType.endsWith("'")) ||
            (ga4ghType.startsWith("\"") && ga4ghType.endsWith("\""))) {
            return ga4ghType.substring(1, ga4ghType.length() - 1);
        } else {
            throw new QueryParsingException("Couldn't parse query: second argument to ga4gh_type must be quoted.");
        }
    }

    // Given tableData representing some search result, applies "type casting" of the result as described by the given
    // parsed ga4gh_type function.
    private void applyGa4ghTypeSqlFunction(SQLFunction ga4ghTypeFunction, TableData tableData) {
        DataModel dataModel = tableData.getDataModel();
        if (dataModel == null) {
            return;
        }

        if (dataModel.getRef() != null) {
            //sanity check
            throw new IllegalArgumentException("Unable to apply SQL function to response with indirect $ref");
        }

        Map<String, ColumnSchema> columnSchemaMap = new HashMap<>(dataModel.getProperties());

        String columnName = (ga4ghTypeFunction.getColumnAlias()) != null ? ga4ghTypeFunction.getColumnAlias() : ga4ghTypeFunction.getArgs().getFirst();
        String ga4ghType = getGa4ghType(ga4ghTypeFunction);

        ColumnSchema newColumnSchema;
        if (ga4ghType.startsWith("$ref:")) {
            String[] parts = ga4ghType.split(":", 2);
            if (parts.length != 2) {
                //This could have been detected earlier, but whatever.
                throw new QueryParsingException("Unexpected second argument to ga4gh_type function, must be a valid JSON schema or the $ref:<URL> shorthand");
            }
            newColumnSchema = ColumnSchema.builder()
                .ref(parts[1])
                .build();
        } else {
            try {
                newColumnSchema = objectMapper.readValue(ga4ghType, ColumnSchema.class);
            } catch (IOException e) {
                throw new QueryParsingException("Unexpected second argument to ga4gh_type function, must be a valid JSON schema or the $ref:<URL> shorthand.",
                    e);
            }
        }

        ColumnSchema columnSchema = columnSchemaMap.get(columnName);
        if (columnSchema == null) {
            throw new QueryParsingException("ga4gh_type was applied to column " + columnName + ", but this column was not found in response.");
        } else {
            columnSchemaMap.put(columnName, newColumnSchema);
        }
        dataModel.setProperties(columnSchemaMap);
    }

    // Perform the given query and gather ALL results, by following Trino's nextUrl links
    // The query should NOT contain any functions that would not be recognized by Trino.
    // The query job records no network: every page is read here, and no page link leaves this method.
    public TableData searchAll(
        String statement,
        HttpServletRequest request,
        Map<String, String> extraCredentials,
        DataModel dataModel
    ) {
        TableData tableData = search(statement, request, NetworkOrigin.NO_PRIVATE_NETWORK, extraCredentials, dataModel);
        while (hasMore(tableData)) {
            log.debug("searchAll: Autoloading next page of data");
            String queryJobId = tableData.getPagination().getQueryJobId();
            String nextSearchPage = tableData.getPagination().getTrinoNextPageUrl().getPath();
            TableData nextPage = getNextSearchPage(nextSearchPage, queryJobId, request, NetworkOrigin.NO_PRIVATE_NETWORK, extraCredentials);
            log.debug("searchAll: nextPage.size(): {}", nextPage.getData().size());
            tableData.append(nextPage);
        }

        if (tableData.getDataModel() == null) {
            throw new DataModelNotDefinedException("The data model cannot be determined.");
        } else if (!tableData.getDataModel().isUsable()) {
            throw new DataModelNotDefinedException("The data model is not usable.");
        }

        return tableData;
    }

    /**
     * Starts {@code query} and returns its first page.
     *
     * @param origin the network the query is started from; only requests from the same network may read its later
     *               pages or cancel it
     */
    public TableData search(
        String query,
        HttpServletRequest request,
        NetworkOrigin origin,
        Map<String, String> extraCredentials,
        DataModel dataModel
    ) {
        String rewrittenQuery = applyQueryRewrites(query);
        TrinoDataPage response = client.query(rewrittenQuery, extraCredentials);
        QueryJob queryJob = createQueryJob(response.id(), query, dataModel, pathOnly(response.nextUri()), origin);
        // The job is over when no page follows this one or when this page cannot be converted, since the caller then
        // has no next page to ask for. Either way, nothing needs the stored query text again.
        boolean pageFollows = false;
        try {
            TableData tableData = toTableData(response, queryJob, request);
            pageFollows = hasMore(tableData);
            return tableData;
        } finally {
            if (!pageFollows) {
                jdbi.useExtension(QueryJobDao.class,
                    dao -> dao.setFinishedAt(tenantContextAccessor.getTenantId(), Instant.now(), queryJob.getId()));
                cancelIfRunning(response, queryJob.getId(), extraCredentials);
            }
        }
    }

    /**
     * Whether {@code page} is one of query {@code queryJobId}'s own result pages: a path under Trino's statement API
     * that names this query. Every other Trino endpoint a relayed path could reach answers false, above all the
     * management path {@code /v1/query/{id}}, a sibling of {@code /v1/statement} whose DELETE cancels a query from
     * its id alone, with no per-page slug for Trino to check.
     * <p>
     * This assumes only that Trino roots its statement API at {@code /v1/statement}, which {@link TrinoHttpClient}
     * assumes as well. It reads nothing into the rest of the path -- the queued/executing split, the slug, the page
     * token -- so a Trino upgrade that changes that shape cannot turn a live query's own pages away.
     */
    private static boolean isStatementPageOf(String page, String queryJobId) {
        String normalized = page.startsWith("/") ? page.substring(1) : page;
        if (!normalized.startsWith("v1/statement/")) {
            return false;
        }
        List<String> segments = List.of(normalized.split("/"));
        // A page Trino issued names this query in one of its segments. A ".." segment is refused because
        // normalizing the relayed URL would let it climb out of the statement API into a sibling endpoint.
        return segments.contains(queryJobId) && !segments.contains("..");
    }

    /**
     * The page {@code page} of query job {@code queryJobId}.
     *
     * @param origin the network the request comes from, which must be the one the query was started from
     * @throws InvalidQueryJobException if the page belongs to another query, there is no such query job, the query
     * was started from another network, or the query job has finished and its query text is cleared
     */
    public TableData getNextSearchPage(
        String page,
        String queryJobId,
        HttpServletRequest request,
        NetworkOrigin origin,
        Map<String, String> extraCredentials
    ) {
        if (!isStatementPageOf(page, queryJobId)) {
            log.info("getNextSearchPage rejecting args: page {} is not a results page of query job {}", page, queryJobId);
            throw new InvalidQueryJobException(queryJobId);
        }
        QueryJob queryJob = getQueryJobFrom(queryJobId, origin);
        if (queryJob.getFinishedAt() != null && (queryJob.getQuery() == null || queryJob.getQuery().isEmpty())) {
            // The job has finished and its query text was cleared, so a page served now would silently lack the
            // types ga4gh_type gives.
            log.info("getNextSearchPage rejecting args: query job {} has finished and its query text is cleared", queryJobId);
            throw new InvalidQueryJobException(queryJobId);
        }

        // A Trino page that cannot be fetched leaves the job open, so the same page can be asked for again.
        TrinoDataPage response = client.next(page, extraCredentials);
        TenantId tenantId = tenantContextAccessor.getTenantId();
        // The job is over when no page follows this one or when this page cannot be converted, since the caller then
        // has no next page to ask for. Either way, nothing needs the stored query text again.
        boolean pageFollows = false;
        try {
            TableData tableData = toTableData(response, queryJob, request);
            log.debug("[getNextSearchPage] query job {} returned {} rows", queryJobId, tableData.getData().size());
            populateTableSchemaIfAvailable(queryJob, tableData);

            Instant currentTime = Instant.now();
            jdbi.useExtension(QueryJobDao.class, dao -> dao.setLastActivityAt(tenantId, currentTime, queryJobId));
            pageFollows = tableData.getPagination().getNextPageUrl() != null;
            return tableData;
        } finally {
            if (!pageFollows) {
                jdbi.useExtension(QueryJobDao.class, dao -> dao.setFinishedAt(tenantId, Instant.now(), queryJobId));
                cancelIfRunning(response, queryJobId, extraCredentials);
            }
        }
    }

    /**
     * Asks Trino to cancel the query when {@code response} names a next page, so a query whose job has finished
     * early does not keep running. This is best effort: a refused or failed cancellation is logged and changes
     * nothing else.
     */
    private void cancelIfRunning(TrinoDataPage response, String queryJobId, Map<String, String> extraCredentials) {
        if (response.nextUri() == null) {
            return;
        }
        cancelInTrino(pathOnly(response.nextUri()), queryJobId, extraCredentials);
    }

    /**
     * Finishes query job {@code queryJobId} and asks Trino to cancel its query, for a job whose next page
     * {@code page} nobody will ask for. Trino holds a query until its client reads the last page or cancels it, so
     * without this the query stays in Trino until the query cleanup sweep cancels it. This is best effort: a refused
     * or failed cancellation is logged and changes nothing else.
     *
     * @param page the next-page path of the query, as this service read it from Trino
     */
    public void abandonQueryJob(String page, String queryJobId, Map<String, String> extraCredentials) {
        jdbi.useExtension(QueryJobDao.class,
            dao -> dao.setFinishedAt(tenantContextAccessor.getTenantId(), Instant.now(), queryJobId));
        cancelInTrino(page, queryJobId, extraCredentials);
    }

    private void cancelInTrino(String page, String queryJobId, Map<String, String> extraCredentials) {
        try {
            int status = client.cancelQuery(page, extraCredentials);
            if (!((status >= 200 && status <= 299) || status == HttpStatus.NOT_FOUND.value())) {
                log.warn("Trino answered {} to the cancellation of query {}", status, queryJobId);
            }
        } catch (RuntimeException e) {
            // Catching this keeps the page's own outcome, which is what the caller is answered with. Only the type is
            // logged, because a message could quote the query.
            log.warn("Could not cancel query {} in Trino: {}", queryJobId, e.getClass().getName());
        }
    }

    /**
     * Cancels the query whose next page is {@code page}. Cancels it in Trino, and updates our bookkeeping to mark
     * the query as finished.
     *
     * @param page the next-page path of the query to cancel
     * @param queryJobId the id of the query to cancel (must match the queryJobId embedded in {@code page})
     * @param origin the network the request comes from, which must be the one the query was started from
     * @param extraCredentials additional credentials required for Trino access
     * @throws InvalidQueryJobException if the page belongs to another query, there is no such query job, the request
     * comes from another network than the query was started from, or Trino does not recognize the page
     */
    public void deleteQueryJob(String page, String queryJobId, NetworkOrigin origin, Map<String, String> extraCredentials) {
        if (!isStatementPageOf(page, queryJobId)) {
            log.info("deleteQueryJob rejecting args: page {} is not a results page of query job {}", page, queryJobId);
            throw new InvalidQueryJobException(queryJobId);
        }

        // This lookup throws if the query job is unknown to us, so nothing below it runs: not the call to Trino,
        // and not the bookkeeping update at the end. It reads our own records and is not a security check -- the
        // queryJobId is guessable, while Trino's random slug in the page path is not. Cancelling a query is
        // therefore exactly as hard as reading its next page: both come down to holding a page path Trino issued,
        // from the network the query was started from.
        getQueryJobFrom(queryJobId, origin);

        int trinoStatus = client.cancelQuery(page, extraCredentials);
        if (trinoStatus == HttpStatus.NOT_FOUND.value()) {
            log.info("Trino does not recognize page {} offered to cancel query job {}", page, queryJobId);
            throw new InvalidQueryJobException(queryJobId);
        }
        if (trinoStatus < 200 || trinoStatus > 299) {
            // The trino client already logged the page path, and the caller doesn't need it repeated back to them
            throw new TrinoUnexpectedHttpResponseException(trinoStatus,
                "Trino answered " + trinoStatus + " when asked to cancel the query.");
        }

        jdbi.useExtension(QueryJobDao.class,
            dao -> dao.setQueryFinishedAndLastActivityTime(tenantContextAccessor.getTenantId(), queryJobId));
    }

    private QueryJob createQueryJob(String queryId, String query, DataModel dataModel, String nextPageUrl, NetworkOrigin origin) {

        String tableSchema = null;
        if (dataModel != null) {
            try {
                tableSchema = new ObjectMapper().writeValueAsString(dataModel);
            } catch (JsonProcessingException ex) {
                throw new RuntimeException("Error while parsing table schema.", ex);
            }
        }

        var currentTime = Instant.now();
        QueryJob queryJob = QueryJob.builder()
            .query(query)
            .id(queryId)
            .tenantId(tenantContextAccessor.getTenantId().getValue())
            .originalTraceId(tracer.currentTraceContext().context().traceId())
            .startedAt(currentTime)
            .lastActivityAt(currentTime)
            .schema(tableSchema)
            .nextPageUrl(nextPageUrl)
            .networkOrigin(origin instanceof NetworkOrigin.PrivateNetwork network ? network.id() : null)
            .build();

        jdbi.useExtension(QueryJobDao.class, dao -> dao.create(queryJob));

        return queryJob;
    }

    private URI computeLinkToSchema(String catalog, String schema, HttpServletRequest request) {
        return UriComponentsBuilder.fromUriString(callbackBaseUrl(request))
            .path("/tables/catalog/{catalog}/schema/{schema}")
            .buildAndExpand(catalog, schema)
            .toUri();
    }

    private PageIndexEntry getPageIndexEntryForCatalog(String catalog, String schema, int page, HttpServletRequest request) {
        URI uri = computeLinkToSchema(catalog, schema, request);
        return PageIndexEntry.builder()
            .catalog(catalog)
            .schema(schema)
            .url(uri)
            .page(page)
            .build();
    }

    private List<PageIndexEntry> generatePageIndex(List<CatalogSchema> catalogSchemas, HttpServletRequest request) {
        final int[] page = { 0 };
        return catalogSchemas.stream()
            .map(catalogSchema -> getPageIndexEntryForCatalog(catalogSchema.catalog(), catalogSchema.schema(), page[0]++, request))
            .toList();
    }

    public TablesList getTables(HttpServletRequest request, Map<String, String> extraCredentials) {
        Set<String> catalogs = getTrinoCatalogs(request, extraCredentials);
        if (catalogs.isEmpty()) {
            return new TablesList(List.of(), null, null);
        }

        List<CatalogSchema> catalogSchemas = catalogs.stream()
            .flatMap(catalog -> getTrinoSchema(request, catalog, extraCredentials)
                .stream()
                .map(schema -> new CatalogSchema(catalog, schema))
            )
            .toList();

        if (catalogSchemas.isEmpty()) {
            return new TablesList(List.of(), null, null);
        }

        CatalogSchema current = catalogSchemas.getFirst();
        CatalogSchema next = catalogSchemas.size() > 1 ? catalogSchemas.get(1) : null;

        TablesList tablesList = getTables(current, next, request, extraCredentials);
        tablesList.setIndex(generatePageIndex(catalogSchemas, request));

        return tablesList;
    }

    /**
     * Retrieves a list of tables within the specified catalog and schema in the Trino database.
     *
     * This method implements pagination through catalogs and schemas to enable browsing of the
     * entire database structure. It determines both the current tables and the "next" set of tables
     * for pagination purposes.
     *
     * @param catalog The name of the catalog containing the schema and tables.
     * @param schemaName The name of the schema within the specified catalog.
     * @param request The HTTP servlet request containing authentication information.
     * @param extraCredentials Additional credentials that may be required for Trino access.
     * @return A TablesList object containing the tables in the specified catalog and schema,
     *         along with pagination information to access the next set of tables.
     * @throws TrinoNoSuchCatalogException If the specified catalog doesn't exist or if the
     *         specified schema doesn't exist within the catalog.
     */
    public TablesList getTablesByCatalogAndSchema(
        String catalog,
        String schemaName,
        HttpServletRequest request,
        Map<String, String> extraCredentials
    ) {

        Set<String> catalogs = getTrinoCatalogs(request, extraCredentials);
        if (!catalogs.contains(catalog)) {
            throw new TrinoNoSuchCatalogException("No such catalog " + catalog);
        }

        List<String> orderedSchemas =
            getTrinoSchema(request, catalog, extraCredentials).stream()
                .sorted()
                .toList();

        int schemaIdx = orderedSchemas.indexOf(schemaName);
        if (schemaIdx == -1) {
            throw new TrinoNoSuchCatalogException(
                "No such schema " + schemaName + " found in catalog " + catalog);
        }

        CatalogSchema current = new CatalogSchema(catalog, schemaName);
        CatalogSchema next;

        if (schemaIdx < orderedSchemas.size() - 1) {
            next = new CatalogSchema(catalog, orderedSchemas.get(schemaIdx + 1));
        } else {
            List<String> orderedCatalogs = catalogs.stream().sorted().toList();
            List<String> followingCatalogs =
                orderedCatalogs.subList(orderedCatalogs.indexOf(catalog) + 1,
                    orderedCatalogs.size());

            next = firstSchemaOfNextNonEmptyCatalog(
                followingCatalogs, request, extraCredentials)
                .orElse(null);
        }

        return getTables(current, next, request, extraCredentials);
    }

    private Optional<CatalogSchema> firstSchemaOfNextNonEmptyCatalog(
        List<String> catalogsAfterCurrent,
        HttpServletRequest request,
        Map<String, String> extraCredentials
    ) {

        return catalogsAfterCurrent.stream()
            .map(cat -> getTrinoSchema(request, cat, extraCredentials).stream()
                .sorted()
                .map(schema -> new CatalogSchema(cat, schema))
                .findFirst()
                .orElse(null))
            .filter(Objects::nonNull)
            .findFirst();
    }

    @Nullable
    private CatalogSchema findNextCatalogWithSchema(
        String catalog,
        HttpServletRequest request,
        Map<String, String> extraCredentials,
        int schemaIdx,
        List<String> orderedSchemas,
        Set<String> catalogs
    ) {
        CatalogSchema next;
        if (schemaIdx < orderedSchemas.size() - 1) {
            next = new CatalogSchema(catalog, orderedSchemas.get(schemaIdx + 1));
        } else {
            List<String> orderedCatalogs = catalogs.stream().sorted().toList();
            int catIdx = orderedCatalogs.indexOf(catalog);

            next = orderedCatalogs.stream()
                .skip(catIdx + 1)
                .map(nextCat -> getTrinoSchema(request, nextCat, extraCredentials).stream()
                    .sorted()
                    .map(sch -> new CatalogSchema(nextCat, sch))
                    .findFirst()
                    .orElse(null))
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
        }
        return next;
    }

    /**
     * Helper method to get tables for a specific catalog/schema and attach a pre-calculated
     * pagination link if the next catalog/schema are known.
     * (This method remains unchanged)
     */

    private TablesList getTables(CatalogSchema current, CatalogSchema next, HttpServletRequest request, Map<String, String> extraCredentials) {
        TrinoCatalog trinoCatalog = new TrinoCatalog(this, callbackBaseUrl(request), current.catalog(), current.schema());
        Pagination nextPage = null;
        if (next != null) {
            nextPage = new Pagination(null, computeLinkToSchema(next.catalog(), next.schema(), request), null);
        }

        return trinoCatalog.getTablesList(nextPage, request, extraCredentials);
    }

    /**
     * Starts reading table {@code tableName} and returns the first page.
     *
     * @param origin the network the read is started from; only requests from the same network may read its later
     *               pages or cancel it
     */
    public TableData getTableData(String tableName, HttpServletRequest request, NetworkOrigin origin, Map<String, String> extraCredentials) {
        if (!isValidTrinoName(tableName)) {
            //triggers a 404.
            throw new TrinoBadlyQualifiedNameException("Invalid tablename " + tableName + " -- expected name in format <catalog>.<schema>.<tableName>");
        }

        // Get table JSON schema from tables registry if one exists for this table (for tables from trino-public)
        DataModel dataModel = getDataModelFromSupplier(tableName);
        TableData tableData = search("SELECT * FROM " + tableName, request, origin, extraCredentials, dataModel);

        // Populate the dataModel only if there is tableData
        if (!tableData.getData().isEmpty()) {

            // If the dataModel is not available from tables-registry, use the one from tableData
            // Fill in the id & comments if the data model is ready
            if (dataModel == null && tableData.getDataModel() != null) {
                dataModel = tableData.getDataModel();
                dataModel.setId(getDataModelId(tableName, request));
                attachCommentsToDataModel(dataModel, tableName, request, extraCredentials);
            } else {
                tableData.setDataModel(dataModel);
            }
        }
        return tableData;
    }

    public TableInfo getTableInfo(
        String tableName,
        HttpServletRequest request,
        Map<String, String> extraCredentials
    ) {
        if (!isValidTrinoName(tableName)) {
            //triggers a 404.
            throw new TrinoBadlyQualifiedNameException("Invalid tablename " + tableName + " -- expected name in format <catalog>.<schema>.<tableName>");
        }

        // Get table JSON schema from tables registry if one exists for this table (for tables from trino-public)
        DataModel dataModel = getDataModelFromSupplier(tableName);
        if (dataModel == null) {
            log.info("Data model supplier returned null for table: '{}'. Falling back to trino query", tableName);
            // since the data model was not found in the supplier, perform a more expensive query to fallback to trino and fetch a single
            // row of data.
            TableData tableData = searchAll("SELECT * FROM " + tableName + " LIMIT 1", request, extraCredentials, dataModel);
            log.info("Data model is empty in tables registry for table {}.", tableName);
            dataModel = tableData.getDataModel();
            dataModel.setId(getDataModelId(tableName, request));
        }

        return new TableInfo(tableName, dataModel.getDescription(), dataModel, null);
    }

    /**
     * Quotes the given string so it can be used in a SQL query as an identifier
     * (for example, a catalog, schema, table, or column name).
     */
    private static String quoteIdentifier(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private boolean isValidTrinoName(String tableName) {
        return qualifiedNameMatcher.matcher(tableName).matches();
    }

    /**
     * Convert a page of trino response data into a page of dataconnect response data.
     *
     * @param trinoPage trino response data to be converted
     * @param queryJob  Trino id for the query
     * @param request   the HTTP Servlet request
     *
     * @return the converted data
     */
    private TableData toTableData(
        TrinoDataPage trinoPage,
        QueryJob queryJob,
        HttpServletRequest request
    ) {
        if (trinoPage.error() != null) {
            handleErrorResponse(trinoPage, queryJob);
        }

        List<Map<String, Object>> data = new ArrayList<>();
        DataModel dataModel = null;
        if (trinoPage.columns() != null) {
            final JsonNode columns = trinoPage.columns();
            dataModel = TrinoSchemaToDataConnectConverter.generateDataModel(columns);
            if (trinoPage.data() != null) {
                for (JsonNode rowNode : trinoPage.data()) {
                    convertTrinoRowToDataConnect(rowNode, dataModel, data);
                }
            }
        }


        // Generate pagination
        Pagination pagination = generatePagination(trinoPage, queryJob, request);
        TableData tableData = new TableData(dataModel, Collections.unmodifiableList(data), null, pagination, queryJob);
        applyResponseTransforms(queryJob, tableData);

        if (tableData.getData().isEmpty()) {
            log.debug("No data in current trino response page");
        } else {
            if (tableData.getDataModel() == null) {
                throw new DataModelNotDefinedException("The data model is null as it cannot be derived from Trino.");
            } else if (!tableData.getDataModel().isUsable()) {
                throw new DataModelNotDefinedException("The data model is not usable. (object = " + tableData.getDataModel() + ")");
            }
        }

        return tableData;
    }

    private void convertTrinoRowToDataConnect(JsonNode rowNode, DataModel dataModel, List<Map<String, Object>> data) {
        Map<String, Object> rowData = new LinkedHashMap<>();
        int i = 0;
        for (Map.Entry<String, ColumnSchema> entry : dataModel.getProperties().entrySet()) {
            rowData.put(entry.getKey(), convertTrinoFieldToDataConnect(entry.getValue(), rowNode.get(i++)));
        }
        data.add(rowData);
    }

    private void handleErrorResponse(TrinoDataPage trinoPage, QueryJob queryJob) {
        jdbi.useExtension(QueryJobDao.class,
            dao -> dao.setQueryFinishedAndLastActivityTime(tenantContextAccessor.getTenantId(), queryJob.getId()));

        TrinoError trinoError = trinoPage.error();
        log.info("Returning Trino exception for query {}: {} {}",
            queryJob.getId(),
            trinoError.getFailureInfo().getType(),
            trinoError.getFailureInfo().getMessage());

        if (trinoError.getErrorName().equals("CATALOG_NOT_FOUND")) {
            throw new TrinoNoSuchCatalogException(trinoError);
        } else if (trinoError.getErrorName().equals("SCHEMA_NOT_FOUND")) {
            throw new TrinoNoSuchSchemaException(trinoError);
        } else if (trinoError.getErrorName().equals("TABLE_NOT_FOUND")) {
            throw new TrinoNoSuchTableException(trinoError);
        } else if (trinoError.getErrorName().equals("COLUMN_NOT_FOUND")) {
            throw new TrinoNoSuchColumnException(trinoError);
        } else if (trinoError.getErrorName().equals(TrinoUnknownTenantException.TRINO_ERROR_NAME)) {
            throw new TrinoUnknownTenantException(trinoError);
        } else if (trinoError.getErrorType().equals("USER_ERROR")) {
            if (trinoError.getErrorName().equals("PERMISSION_DENIED")) {
                if (trinoError.getMessage().contains("Access Denied: HTTP 500")) {
                    throw new TrinoInternalErrorException(trinoError);
                } else if (trinoError.getMessage().contains("Access Denied: HTTP 404")) {
                    throw new TrinoNoSuchTableException(trinoError);
                } else if (trinoError.getMessage().contains("Access Denied: HTTP 401")) {
                    throw new TrinoUserUnauthorizedException(trinoError);
                } else if (trinoError.getMessage().contains("Access Denied: HTTP 403")) {
                    throw new TrinoUserForbiddenException(trinoError);
                }
            }
            //Most other USER_ERRORs are bad queries and should likely return BAD_REQUEST error code.
            throw new TrinoInvalidQueryException(trinoError);
        } else if (trinoError.getErrorType().equals("INSUFFICIENT_RESOURCES")) {
            throw new TrinoInsufficientResourcesException(trinoError);
        } else {
            // For unexpected exceptions, it's usually a programming error or a tricky configuration issue.
            // Either way, we need more diagnostic information. This is the only place where this stack trace
            // will be logged. Only the exception type and message is sent to the client.
            log.warn("Internal error in query {}: {}", queryJob.getId(), trinoError);
            throw new TrinoInternalErrorException(trinoError.withoutStackTraces());
        }
    }

    // Parses the saved query identified by queryJobId, finds all functions that transform the response in some way,
    // and applies them to the response represented by tableData.
    private void applyResponseTransforms(QueryJob queryJob, final TableData tableData) {
        String query = queryJob.getQuery();
        Stream<SQLFunction> responseTransformingFunctions = parseSQLBiFunctions(query);

        responseTransformingFunctions
            .filter(sqlFunction -> sqlFunction.functionName.equals("ga4gh_type"))
            .forEach(sqlFunction -> applyGa4ghTypeSqlFunction(sqlFunction, tableData));
    }

    @SneakyThrows
    private Pagination generatePagination(TrinoDataPage trinoPage, QueryJob queryJob, HttpServletRequest request) {
        URI nextPageUri = null;
        URI trinoNextPageUri = null;
        if (trinoPage.nextUri() != null) {
            log.debug("generatePagination: ***** BEGIN with nextUri *****");
            final String rawTrinoResponseUri = trinoPage.nextUri();
            log.debug("generatePagination: rawTrinoResponseUri => {}", rawTrinoResponseUri);
            final String rawTrinoRelayedPath = pathOnly(rawTrinoResponseUri);
            log.debug("generatePagination: rawTrinoRelayedPath => {}", rawTrinoRelayedPath);
            final String localForwardedPath = String.format("/search/%s", rawTrinoRelayedPath);
            log.debug("generatePagination: localForwardedPath => {}", localForwardedPath);

            nextPageUri = URI.create(callbackBaseUrl(request) + localForwardedPath);
            log.debug("generatePagination: nextPageUri => {}", nextPageUri);
            trinoNextPageUri = URI.create(rawTrinoRelayedPath);
            log.debug("generatePagination: trinoNextPageUri => {}", trinoNextPageUri);
            log.debug("generatePagination: ***** END *****");
        }

        return new Pagination(queryJob.getId(), nextPageUri, trinoNextPageUri);
    }

    /**
     * The path of a Trino-issued URL, with its scheme and host stripped. Trino hands back an absolute URL, but this
     * service only ever needs the path -- for relaying back to a caller, or for storing as a query job's
     * {@code next_page_url} -- and never the host, so nothing downstream (not even {@link TrinoHttpClient}) accepts
     * or has to account for an absolute one.
     */
    private static String pathOnly(String trinoUrl) {
        return trinoUrl == null ? null : URI.create(trinoUrl).getPath().replaceFirst("^/+", "");
    }

    /**
     * Returns the absolute base URL that the original caller (who may be behind an HTTP proxy) should use to reach
     * the resources of this server that answer under the same prefix as the current request. The returned URL string
     * will be of the form {@code https://example.com:1234/forwarded/prefix/tenants/{tenantId}}.
     * It will always have a protocol and host. It will have a port if the port is not the default for the protocol.
     * It may or may not have a path (depending on X-Forwarded-Prefix and on whether the caller addressed a tenant),
     * and it will never end with a slash.
     * <p>
     * This service builds every link it hands back on this URL, so a caller that addressed a tenant gets that
     * tenant's paths back and a caller that used the legacy paths keeps getting legacy ones. The prefix comes from
     * the request rather than from the tenant context because the two differ for a legacy request: that request
     * resolves to the management tenant while naming no tenant in its URLs.
     *
     * @param request Http Servlet Request
     * @return Base URL
     */
    private String callbackBaseUrl(HttpServletRequest request) {

        if (log.isDebugEnabled()) {
            request.getHeaderNames().asIterator().forEachRemaining(headerName -> {
                if (List.of("authorization", "cookie").contains(headerName.toLowerCase())) {
                    log.debug("callbackBaseUrl: Request Header: {} => [obscured]", headerName);
                } else {
                    log.debug("callbackBaseUrl: Request Header: {} => [{}]", headerName, request.getHeader(headerName));
                }
            });
        }

        final var forwardedProtocol = request.getHeader("X-Forwarded-Proto");
        final var forwardedHost = request.getHeader("X-Forwarded-Host");
        final var forwardedPort = request.getHeader("X-Forwarded-Port");
        final var forwardedPrefix = request.getHeader("X-Forwarded-Prefix");
        log.debug("Forwarded headers: protocol={}, host={}, port={}, prefix={}", forwardedProtocol, forwardedHost, forwardedPort, forwardedPrefix);

        ServletUriComponentsBuilder urlBuilder = ServletUriComponentsBuilder.fromContextPath(request);
        if (forwardedProtocol != null) {
            urlBuilder.scheme(forwardedProtocol);
        }
        if (forwardedHost != null) {
            urlBuilder.host(forwardedHost);
        }
        if (forwardedPort != null) {
            // we need to eliminate the default port numbers because of Wallet pickiness
            String scheme = urlBuilder.build().getScheme();
            if (("https".equals(scheme) && !forwardedPort.equals("443")) ||
                ("http".equals(scheme) && !forwardedPort.equals("80"))) {
                urlBuilder.port(Integer.parseInt(forwardedPort));
            }
        }
        if (forwardedPrefix != null) {
            urlBuilder.path(stripTrailingSlashes(forwardedPrefix));
        }
        tenantPathPrefix(request).ifPresent(urlBuilder::path);

        String result = urlBuilder.build().toUriString();
        log.debug("Final callback URL: " + result);
        return result;
    }

    /**
     * The {@code /tenants/{tenantId}} segment pair the caller addressed, if the caller addressed one. The request
     * boundary has already resolved the tenant it names, and rejects an unknown one.
     */
    private static Optional<String> tenantPathPrefix(HttpServletRequest request) {
        Matcher matcher = TENANT_PATH_PREFIX.matcher(request.getRequestURI().substring(request.getContextPath().length()));
        return matcher.find() ? Optional.of(matcher.group()) : Optional.empty();
    }

    private static String stripTrailingSlashes(String str) {
        while (str.endsWith("/")) {
            str = str.substring(0, str.length() - 1);
        }
        return str;
    }

    private static <T, K, U> Collector<T, ?, Map<K, U>> toLinkedHashMap(
        Function<? super T, ? extends K> keyMapper,
        Function<? super T, ? extends U> valueMapper
    ) {
        return Collectors.toMap(keyMapper,
            valueMapper,
            (k, v) -> {
                throw new UnexpectedQueryResponseException("Duplicate key " + k);
            },
            LinkedHashMap::new);
    }


    /**
     * Converts a single value from a row from a trino response json into a value for a row for a dataconnect response.
     * This method is recursive, and will call itself for nested structures.
     * The conversion is based on the schema of the column from the trino data page.
     *
     * @param trinoColumnSchema The schema of the row, from the trino response
     * @param trinoData         The row data to be converted
     * @return the converted row
     */
    private Object convertTrinoFieldToDataConnect(ColumnSchema trinoColumnSchema, JsonNode trinoData) {
        switch (trinoColumnSchema.getRawType()) {
            case "map" -> {
                return convertMapColumn(trinoColumnSchema, trinoData);
            }
            case "row" -> {
                return convertRowColumn(trinoColumnSchema, trinoData);
            }
            case "array" -> {
                return convertArrayColumn(trinoColumnSchema, trinoData);
            }
            case "json" -> {
                return convertJsonColumn(trinoData);
            }
            default -> {
                return convertSimpleColumn(trinoColumnSchema, trinoData);
            }
        }
    }

    private static @Nullable Object convertSimpleColumn(ColumnSchema columnSchema, JsonNode trinoData) {
        if (trinoData.isTextual()) {
            //currently only textual types are transformed.
            TrinoDataTransformer transformer = JsonAdapter.getTrinoDataTransformer(columnSchema.getRawType());
            if (transformer == null) {
                return trinoData.asText();
            } else {
                return transformer.transform(trinoData.asText());
            }
        } else if (trinoData.isBoolean()) {
            return trinoData.asBoolean();
        } else if (trinoData.isIntegralNumber()) {
            return trinoData.asLong();
        } else if (trinoData.isFloatingPointNumber()) {
            return trinoData.asDouble();
        } else if (trinoData.isNull()) {
            return null;
        } else {
            throw new UnexpectedQueryResponseException("Unexpected value type in data for schema " + columnSchema);
        }
    }

    private JsonNode convertJsonColumn(JsonNode trinoData) {
        try {
            return objectMapper.readTree(trinoData.asText());
        } catch (JsonProcessingException e) {
            throw new UnexpectedQueryResponseException(
                "JSON came back badly formatted: trinoDataArray.asText() = " + trinoData.asText() + ". Exception message=" + e.getMessage());
        }
    }

    private @Nullable List<Object> convertArrayColumn(ColumnSchema columnSchema, JsonNode trinoData) {
        if (trinoData.getNodeType() == JsonNodeType.ARRAY) {
            ColumnSchema itemSchema = columnSchema.getItems();
            return StreamSupport.stream(trinoData.spliterator(), false)
                .map(arrayValue -> convertTrinoFieldToDataConnect(itemSchema, arrayValue))
                .toList();
        } else if (trinoData.getNodeType() == JsonNodeType.NULL) {
            return null;
        } else {
            throw new UnexpectedQueryResponseException("Expected array of values for schema " + columnSchema);
        }
    }

    private @Nullable Map<String, Object> convertRowColumn(ColumnSchema columnSchema, JsonNode trinoData) {
        if (trinoData.getNodeType() == JsonNodeType.OBJECT) {
            return convertRowColumnFromObject(columnSchema, trinoData);
        } else if (trinoData.getNodeType() == JsonNodeType.ARRAY) {
            return convertRowColumnFromArray(columnSchema, trinoData);
        } else if (trinoData.getNodeType() == JsonNodeType.NULL) {
            return null;
        } else {
            throw new UnexpectedQueryResponseException("Expected object of row values for schema " + columnSchema);
        }
    }

    /**
     * Convert a row from a trino response json into a row for a dataconnect response.
     * In some cases, e.g. the memory schema, the row is represented as a JSON Array.
     *
     * @param columnSchema The schema of the column, from the trino response
     * @param trinoData    The row data to be converted
     * @return the converted row
     */
    private @NotNull Map<String, Object> convertRowColumnFromArray(ColumnSchema columnSchema, JsonNode trinoData) {
        int j = 0;
        Map<String, Object> row = new LinkedHashMap<>();
        for (Map.Entry<String, ColumnSchema> rowPropertyTypeInfo : columnSchema.getProperties().entrySet()) {
            JsonNode rowValue = trinoData.get(j++);
            row.put(rowPropertyTypeInfo.getKey(), convertTrinoFieldToDataConnect(rowPropertyTypeInfo.getValue(), rowValue));
        }
        return row;
    }

    /**
     * Convert a row from a trino response json into a row for a dataconnect response.
     * In some cases, e.g. ORC files, the row is represented as a JSON object.
     *
     * @param columnSchema The schema of the column, from the trino response
     * @param trinoData    The row data to be converted
     * @return the converted row
     */
    private Map<String, Object> convertRowColumnFromObject(ColumnSchema columnSchema, JsonNode trinoData) {
        return Streams.stream(trinoData.fields())
            .map(mapEntry ->
                Map.entry(mapEntry.getKey(), convertTrinoFieldToDataConnect(columnSchema.getProperties().get(mapEntry.getKey()), mapEntry.getValue()))
            )
            .collect(toLinkedHashMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private Map<String, Object> convertMapColumn(ColumnSchema columnSchema, JsonNode trinoData) {
        // Expected data format under trinoData:
        // {
        //   "key1": "value1",
        //   "key2": "value2",
        //   ...
        // }
        if (trinoData.getNodeType() == JsonNodeType.NULL) {
            return null;
        }
        if (trinoData.getNodeType() != JsonNodeType.OBJECT) {
            throw new UnexpectedQueryResponseException("Unexpected value for map-typed data: " + trinoData + " for schema " + columnSchema);
        }

        ColumnSchema mapEntryColumnSchema = columnSchema.getProperties().get("value");
        return Streams.stream(trinoData.fields())
            .map(mapEntry -> Map.entry(mapEntry.getKey(), convertTrinoFieldToDataConnect(mapEntryColumnSchema, mapEntry.getValue())))
            .collect(toLinkedHashMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private Set<String> getTrinoCatalogs(HttpServletRequest request, Map<String, String> extraCredentials) {
        String cacheKey = getCacheKey(extraCredentials);
        return trinoCatalogCache.computeIfAbsent(cacheKey, k -> getTrinoCatalogsNoCache(request, extraCredentials));
    }

    /**
     * Get a list of the catalogs served by the connected instance of Trino.
     *
     * @return A List of Strings, where each String is the name of the catalog.
     */
    private Set<String> getTrinoCatalogsNoCache(HttpServletRequest request, Map<String, String> extraCredentials) {
        TableData catalogs = searchAll("SHOW CATALOGS", request, extraCredentials, null);
        Set<String> catalogSet = new LinkedHashSet<>();
        for (Map<String, Object> row : catalogs.getData()) {
            String catalog = (String) row.get("Catalog");
            if (applicationConfig.getHiddenCatalogs().contains(catalog.toLowerCase())) {
                log.debug("Ignoring catalog {}", catalog);
                continue;
            }

            log.trace("Found catalog {}", catalog);
            if (catalogSet.contains(catalog)) {
                throw new AssertionError("Unexpected duplicate catalog " + catalog);
            }
            catalogSet.add(catalog);
        }
        return catalogSet;
    }


    private Set<String> getTrinoSchema(HttpServletRequest request, String catalog, Map<String, String> extraCredentials) {
        String cacheKey = getCacheKey(catalog, extraCredentials);
        return trinoSchemaCache.computeIfAbsent(cacheKey, k -> getTrinoSchemaNoCache(request, catalog, extraCredentials));
    }

    @NotNull
    private Set<String> getTrinoSchemaNoCache(HttpServletRequest request, String catalog, Map<String, String> extraCredentials) {
        TableData schemas = searchAll("select schema_name from %s.information_schema.schemata".formatted(catalog), request, extraCredentials, null);
        Set<String> schemasSet = new LinkedHashSet<>();
        for (Map<String, Object> row : schemas.getData()) {
            String schema = (String) row.get("schema_name");
            if (schemasSet.contains(schema)) {
                throw new AssertionError("Unexpected duplicate schema " + schema);
            }
            if ("information_schema".equalsIgnoreCase(schema)) {
                log.debug("Ignoring schema {}", schema);
                continue;
            }
            schemasSet.add(schema);
        }
        return schemasSet;
    }

    /**
     * Catalog and schema listings differ per tenant, and an anonymous caller supplies no token that would tell one
     * tenant's listing from another's, so every key names the tenant.
     */
    private String getCacheKey(Map<String, String> extraCredentials) {
        String userToken = extraCredentials.get("userToken");
        return tenantContextAccessor.getTenantId().asString() + "_" + (userToken == null ? "anonymous" : userToken);
    }


    private String getCacheKey(String catalog, Map<String, String> extraCredentials) {
        return catalog + "_" + getCacheKey(extraCredentials);
    }

    private void attachCommentsToDataModel(
        DataModel dataModel,
        String tableName,
        HttpServletRequest request,
        Map<String, String> extraCredentials
    ) {
        if (dataModel == null) {
            return;
        }

        Map<String, ColumnSchema> dataModelProperties = dataModel.getProperties();

        if (dataModelProperties == null) {
            return;
        }

        if (!isValidTrinoName(tableName)) {
            //triggers a 404.
            throw new TrinoBadlyQualifiedNameException("Invalid tablename " + tableName + " -- expected name in format <catalog>.<schema>.<tableName>");
        }

        // DESCRIBE isn't a FROM/JOIN clause, so quoteTableNamesInQuery's rewrite (applied to search()'s query, not
        // this one) never reaches it; each part is quoted here directly instead.
        String[] parts = tableName.split("\\.", 3);
        String quotedTableName = quoteIdentifier(parts[0]) + "." + quoteIdentifier(parts[1]) + "." + quoteIdentifier(parts[2]);
        TableData describeData = searchAll("DESCRIBE " + quotedTableName, request, extraCredentials, null);

        for (Map<String, Object> describeRow : describeData.getData()) {
            final String columnName = (String) describeRow.get("Column");
            final String comment = (String) describeRow.get("Comment");

            if (dataModelProperties.containsKey(columnName) && comment != null && !comment.isBlank()) {
                dataModelProperties.get(columnName).setComment(comment);
            }
        }
    }

    private URI getDataModelId(String tableName, HttpServletRequest request) {
        String refHost = callbackBaseUrl(request);
        return URI.create(String.format("%s/table/%s/info", refHost, tableName));
    }

    private DataModel getDataModelFromSupplier(String tableName) {
        for (DataModelSupplier dataModelSupplier : dataModelSuppliers) {
            log.debug("Trying to get data model for {} from {}", tableName, dataModelSupplier.getClass());
            final var dataModel = dataModelSupplier.supply(tenantContextAccessor.getTenantId(), tableName);
            if (dataModel != null) {
                log.debug("Using data model from {}", dataModelSupplier.getClass());
                return dataModel;
            } else {
                log.debug("Got null data model from {}", dataModelSupplier.getClass());
            }
        }
        log.info("No DataModelSupplier had a data model for {}. Returning null.", tableName);
        return null;
    }

    private void populateTableSchemaIfAvailable(QueryJob queryJob, TableData tableData) {
        if (queryJob.getSchema() != null) {
            try {
                log.debug("Using table schema from queryJob");
                tableData.setDataModel(objectMapper.readValue(queryJob.getSchema(), DataModel.class));
            } catch (IOException ex) {
                throw new UncheckedIOException("Exception while reading table schema from queryJob", ex);
            }
        }
        log.debug("No table schema from queryJob");
    }

    /**
     * The query job with the given id <em>in the request's tenant</em>. A job of another tenant is as good as
     * absent here, so a query job id learned elsewhere reveals nothing across the tenant boundary.
     */
    private QueryJob getQueryJob(String id) {
        return jdbi.withExtension(QueryJobDao.class, dao -> dao.get(tenantContextAccessor.getTenantId(), id))
            .orElseThrow(() -> new InvalidQueryJobException(id));
    }

    /**
     * Query job {@code id}, when a request from {@code origin} may continue it: a query started from a private network
     * may be continued only from that network. Trino checks a query's access once, when it plans the query, so its later
     * pages carry the access of the network it was started from. Any other request is told there is no such query job.
     */
    private QueryJob getQueryJobFrom(String id, NetworkOrigin origin) {
        QueryJob queryJob = getQueryJob(id);
        String startedFrom = queryJob.getNetworkOrigin();
        if (startedFrom != null && !new NetworkOrigin.PrivateNetwork(startedFrom).equals(origin)) {
            log.info("Refusing query job {}: it was started from private network {}, and this request comes from {}",
                id, startedFrom, origin);
            throw new InvalidQueryJobException(id);
        }
        return queryJob;
    }

    /**
     * Applies all query rewrites in sequence.
     * Add new rewrite steps here to keep the transformation pipeline in one place
     * @param query input query
     */
    private String applyQueryRewrites(String query) {
        String result = query;
        result = rewriteFunctionNameIndex(result, "ga4gh_type", 0);
        result = quoteTableNamesInQuery(result);
        return result;
    }

    /**
     * Quotes fully-qualified table names in FROM and JOIN clauses.
     * Converts "FROM catalog.schema.table" to "FROM \"catalog\".\"schema\".\"table\"".
     * This prevents SQL parsing errors when table names start with numbers (e.g., "03_chris").
     * @param query input query
     */
    private String quoteTableNamesInQuery(String query) {
        Matcher matcher = FROM_TABLE_PATTERN.matcher(query);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String keyword = matcher.group(1);
            String catalog = matcher.group(2);
            String schema = matcher.group(3);
            String table = matcher.group(4);
            String replacement = keyword + " " +
                quoteIdentifier(catalog) + "." +
                quoteIdentifier(schema) + "." +
                quoteIdentifier(table);
            matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);
        String transformedQuery = result.toString();
        if (!transformedQuery.equals(query)) {
            log.debug("Quoted table names in query");
        }
        return transformedQuery;
    }

}
