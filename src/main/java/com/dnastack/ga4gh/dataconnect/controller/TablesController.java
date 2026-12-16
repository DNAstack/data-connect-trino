package com.dnastack.ga4gh.dataconnect.controller;

import com.dnastack.audit.aspect.AuditActionUri;
import com.dnastack.audit.aspect.AuditEventCustomize;
import com.dnastack.audit.aspect.AuditIgnore;
import com.dnastack.audit.aspect.AuditIgnoreHeaders;
import com.dnastack.ga4gh.dataconnect.adapter.security.ClientSuppliedCredentialsReader;
import com.dnastack.ga4gh.dataconnect.adapter.shared.QueryJobAppenderAuditEventCustomizer;
import com.dnastack.ga4gh.dataconnect.adapter.trino.TrinoDataConnectAdapter;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.TableApiErrorException;
import com.dnastack.ga4gh.dataconnect.model.NetworkOrigin;
import com.dnastack.ga4gh.dataconnect.model.TableData;
import com.dnastack.ga4gh.dataconnect.model.TableInfo;
import com.dnastack.ga4gh.dataconnect.model.TablesList;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedList;
import java.util.List;

@Slf4j
@RestController
public class TablesController {

    private final TrinoDataConnectAdapter trinoDataConnectAdapter;
    private final ClientSuppliedCredentialsReader clientSuppliedCredentialsReader;

    @Autowired
    public TablesController(TrinoDataConnectAdapter trinoDataConnectAdapter,
                            ClientSuppliedCredentialsReader clientSuppliedCredentialsReader) {
        this.trinoDataConnectAdapter = trinoDataConnectAdapter;
        this.clientSuppliedCredentialsReader = clientSuppliedCredentialsReader;
    }

    @AuditActionUri("data-connect:info")
    @AuditIgnoreHeaders("GA4GH-Search-Authorization")
    @PreAuthorize("hasAuthority('SCOPE_data-connect:info') && @accessEvaluator.canAccessTenantResource('/tables', 'data-connect:info', 'data-connect:info')")
    @GetMapping(value = {"/tables", "/tenants/{tenantId}/tables"})
    public ResponseEntity<TablesList> getTables(HttpServletRequest request,
                                                @AuditIgnore @RequestHeader(value = "GA4GH-Search-Authorization", defaultValue = "") List<String> clientSuppliedCredentials) {
        TablesList tablesList;

        try {
            tablesList = trinoDataConnectAdapter
                .getTables(request, clientSuppliedCredentialsReader.parse(clientSuppliedCredentials));
        } catch (Exception ex) {
            throw new TableApiErrorException(ex);
        }

        return ResponseEntity.ok().headers(getExtraAuthHeaders(tablesList)).body(tablesList);
    }

    // Each page of the GET /tables result covers one catalog and schema, and that result's index lists every
    // page. This endpoint is how a client jumps straight to one of them.
    @AuditActionUri("data-connect:get-tables-in-catalog")
    @AuditIgnoreHeaders("GA4GH-Search-Authorization")
    // The resource below names a point in the logical space that wallet policies are written against. That space
    // is shared with collection-service and outlives any one route, so the resource stops at the catalog on
    // purpose and is not this endpoint's path. Changing it means changing policies in every environment.
    @PreAuthorize("hasAuthority('SCOPE_data-connect:info') && @accessEvaluator.canAccessTenantResource('/tables/catalog/' + #catalogName, 'data-connect:info', 'data-connect:info')")
    @GetMapping(value = {"/tables/catalog/{catalogName}/schema/{schemaName}",
                         "/tenants/{tenantId}/tables/catalog/{catalogName}/schema/{schemaName}"})
    public ResponseEntity<TablesList> getTablesByCatalogAndSchema(@PathVariable("catalogName") String catalogName,
                                                                  @PathVariable("schemaName") String schemaName,
                                                                  HttpServletRequest request,
                                                                  @AuditIgnore @RequestHeader(value = "GA4GH-Search-Authorization", defaultValue = "") List<String> clientSuppliedCredentials) {
        TablesList tablesList;

        try {
            tablesList = trinoDataConnectAdapter
                    .getTablesByCatalogAndSchema(catalogName, schemaName, request, clientSuppliedCredentialsReader.parse(clientSuppliedCredentials));
        } catch (Exception ex) {
            // The catalog and schema, which the advice that reports this failure does not have. That advice
            // decides the severity and carries the stack trace, so neither is repeated here.
            log.info("Could not get tables for catalog {} and schema {}", catalogName, schemaName);
            throw new TableApiErrorException(ex);
        }

        return ResponseEntity.ok().headers(getExtraAuthHeaders(tablesList)).body(tablesList);
    }

    @AuditActionUri("data-connect:get-table-info")
    @AuditIgnoreHeaders("GA4GH-Search-Authorization")
    @PreAuthorize("hasAuthority('SCOPE_data-connect:info') && @accessEvaluator.canAccessTenantResource('/table/' + #table_name + '/info', 'data-connect:info', 'data-connect:info')")
    @GetMapping(value = {"/table/{table_name}/info", "/tenants/{tenantId}/table/{table_name}/info"})
    public TableInfo getTableInfo(@PathVariable("table_name") String tableName,
                                  HttpServletRequest request,
                                  @AuditIgnore @RequestHeader(value = "GA4GH-Search-Authorization", defaultValue = "") List<String> clientSuppliedCredentials) {

        TableInfo tableInfo;

        try {
            log.debug("Getting info for table {}", tableName);
            tableInfo = trinoDataConnectAdapter
                .getTableInfo(tableName, request, clientSuppliedCredentialsReader.parse(clientSuppliedCredentials));
        } catch (Exception ex) {
            throw new TableApiErrorException(ex);
        }

        return tableInfo;
    }

    @AuditActionUri("data-connect:get-table-data")
    @AuditIgnoreHeaders("GA4GH-Search-Authorization")
    @AuditEventCustomize(QueryJobAppenderAuditEventCustomizer.class)
    @PreAuthorize("hasAuthority('SCOPE_data-connect:data') && @accessEvaluator.canAccessTenantResource('/table/' + #table_name + '/data', 'data-connect:data', 'data-connect:data')")
    @GetMapping(value = {"/table/{table_name}/data", "/tenants/{tenantId}/table/{table_name}/data"})
    public TableData getTableData(@PathVariable("table_name") String tableName,
                                  HttpServletRequest request,
                                  @RequestHeader(value = NetworkOrigin.HEADER, required = false) String networkOriginHeader,
                                  @AuditIgnore @RequestHeader(value = "GA4GH-Search-Authorization", defaultValue = "") List<String> clientSuppliedCredentials) {

        TableData tableData;

        try {
            tableData = trinoDataConnectAdapter
                .getTableData(tableName, request, NetworkOrigin.fromHeader(networkOriginHeader), clientSuppliedCredentialsReader.parse(clientSuppliedCredentials));
        } catch (Exception ex) {
            throw new TableApiErrorException(ex);
        }

        return tableData;
    }

    private static String escapeQuotes(String s) {
        return s.replace("\"", "\\\"");
    }

    private HttpHeaders getExtraAuthHeaders(TablesList listTables) {
        HttpHeaders headers = new HttpHeaders();

        if (listTables.getErrors() != null) {
            final List<String> unauthenticatedRealmNames = new LinkedList<>();

            listTables.getErrors().forEach(error -> {
                if (error.getStatus() == HttpStatus.UNAUTHORIZED.value()) {
                    unauthenticatedRealmNames.add(error.getSource());
                }
            });

            if (listTables.getErrors().size() == unauthenticatedRealmNames.size()) {
                headers.add("WWW-Authenticate",
                    "GA4GH-Search realm:\"" + escapeQuotes(unauthenticatedRealmNames.get(0)) + "\"");
            }
        }

        return headers;
    }
}
