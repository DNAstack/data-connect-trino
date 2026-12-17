package com.dnastack.ga4gh.dataconnect.adapter.trino.exception;

import com.dnastack.ga4gh.dataconnect.model.NetworkOrigin;
import org.springframework.http.HttpStatus;

/**
 * The {@value NetworkOrigin#HEADER} header names neither {@value NetworkOrigin#NO_PRIVATE_NETWORK_HEADER_VALUE} nor a
 * private network id. The message is answered to the caller.
 */
public class MalformedNetworkOriginException extends RuntimeException implements HasHttpStatus {

    public MalformedNetworkOriginException() {
        super("The %s header must be %s or a private network id".formatted(
            NetworkOrigin.HEADER, NetworkOrigin.NO_PRIVATE_NETWORK_HEADER_VALUE));
    }

    @Override
    public HttpStatus httpStatus() {
        return HttpStatus.BAD_REQUEST;
    }
}
