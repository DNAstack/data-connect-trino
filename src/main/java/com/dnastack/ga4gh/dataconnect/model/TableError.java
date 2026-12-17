package com.dnastack.ga4gh.dataconnect.model;

import com.dnastack.ga4gh.dataconnect.adapter.shared.AuthRequiredException;
import com.dnastack.ga4gh.dataconnect.adapter.shared.DataConnectAuthRequest;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.*;
import com.dnastack.tenancy.model.Tenants;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;

import java.io.UncheckedIOException;

@Slf4j
@Data
public class TableError {
    private String source;
    private int status; // HTTP status
    private String title;
    private String details;
    /**
     * Not in the Data Connect specification: the RFC 9457 problem type of an error that callers need to recognize,
     * such as {@code Tenants.UNKNOWN_TENANT_PROBLEM_TYPE}. Absent for other errors.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String type;

    public static TableError fromThrowable(final Throwable throwable, final String catalogName) {
        log.debug("Converting this exception to a TableError", throwable);
        TableError error = new TableError();
        error.setTitle("Encountered an unexpected error");
        error.setStatus(getResponseStatus(throwable));
        error.setDetails(throwable.getClass().getName());
        error.setSource(catalogName);

        if (throwable instanceof AuthRequiredException authRequiredException) {
            DataConnectAuthRequest dataConnectAuthRequest = authRequiredException.getAuthorizationRequest();
            error.setTitle("Authentication Required");
            error.setSource(dataConnectAuthRequest.getKey());
            error.setDetails("User is not authorized to access catalog: " + dataConnectAuthRequest.getKey()
                + ", request requires additional authorization information");
        } else if (throwable instanceof TrinoUnexpectedHttpResponseException || throwable instanceof TrinoIOException) {
            error.setTitle(throwable.getMessage());
        } else if (throwable instanceof TrinoBadlyQualifiedNameException) {
            error.setTitle(throwable.getMessage());
        } else if (throwable instanceof InvalidQueryJobException invalidQueryJobException) {
            error.setTitle("The query corresponding to this search could not be found (" + invalidQueryJobException.getQueryJobId() + ")");
        } else if (throwable instanceof ClientSuppliedCredentialsException || throwable instanceof MalformedNetworkOriginException) {
            // Refused at the request boundary, so the message says what the caller has to change.
            error.setTitle(throwable.getMessage());
        } else if (throwable instanceof QueryParsingException) {
            error.setTitle("Unable to parse query");
        } else if (throwable instanceof UncheckedIOException) {
            error.setTitle("IO Error");
            error.setDetails(throwable.getMessage());
        } else if (throwable instanceof UnexpectedQueryResponseException) {
            error.setTitle("Unexpected query response");
            error.setDetails(throwable.getMessage());
        } else if (throwable instanceof TrinoInvalidQueryException && throwable.getMessage() != null && throwable.getMessage().endsWith("USER_CANCELED")) {
            error.setTitle("Query was canceled");
            error.setDetails(throwable.getMessage());
        } else if (throwable instanceof TrinoUnknownTenantException) {
            error.setTitle("A service this query depends on hasn't learned of the tenant yet");
            error.setDetails(throwable.getMessage());
            error.setType(Tenants.UNKNOWN_TENANT_PROBLEM_TYPE.toString());
        } else if (throwable instanceof TrinoErrorException) {
            error.setTitle("Trino error");
            error.setDetails(throwable.getMessage());
        }

        log.debug("Converted exception to {}", error, throwable);
        return error;
    }

    private static int getResponseStatus(Throwable throwable) {
        HttpStatus status = HttpStatus.INTERNAL_SERVER_ERROR;
        if (throwable instanceof HasHttpStatus hasHttpStatus) {
            status = hasHttpStatus.httpStatus();
        }

        return status.value();
    }
}
