package com.dnastack.ga4gh.dataconnect.model;

import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.MalformedNetworkOriginException;

import java.util.regex.Pattern;

/**
 * The network a request came from: a private network, or none. The gateway names it in the {@value #HEADER} header on
 * every external request, and a service relaying a request passes on the origin it was given.
 */
public sealed interface NetworkOrigin {

    /** The header naming a request's network: a private network's id, or {@value #NO_PRIVATE_NETWORK_HEADER_VALUE}. */
    String HEADER = "DNAstack-Network-Origin";

    String NO_PRIVATE_NETWORK_HEADER_VALUE = "public";

    NetworkOrigin NO_PRIVATE_NETWORK = new NoPrivateNetwork();

    /** From the public internet, or from inside the cluster with no network named. */
    record NoPrivateNetwork() implements NetworkOrigin {
    }

    /**
     * A private network id: 1-47 lower-case letters, digits or hyphens, starting and ending with a letter or digit. The
     * same rule as collection-service's, which names the networks.
     */
    Pattern NETWORK_ID = Pattern.compile("[a-z0-9]([a-z0-9-]{0,45}[a-z0-9])?");

    /** From the private network {@code id}. */
    record PrivateNetwork(String id) implements NetworkOrigin {
        public PrivateNetwork {
            if (id == null || !NETWORK_ID.matcher(id).matches() || NO_PRIVATE_NETWORK_HEADER_VALUE.equals(id)) {
                throw new IllegalArgumentException("[%s] is not a private network id".formatted(id));
            }
        }
    }

    /**
     * The origin a {@value #HEADER} header value names, ignoring surrounding whitespace. An absent header names no
     * private network.
     *
     * @throws MalformedNetworkOriginException when the value is neither {@value #NO_PRIVATE_NETWORK_HEADER_VALUE} nor a
     *                                         private network id
     */
    static NetworkOrigin fromHeader(String headerValue) {
        if (headerValue == null) {
            return NO_PRIVATE_NETWORK;
        }
        String value = headerValue.trim();
        if (NO_PRIVATE_NETWORK_HEADER_VALUE.equals(value)) {
            return NO_PRIVATE_NETWORK;
        }
        if (!NETWORK_ID.matcher(value).matches()) {
            throw new MalformedNetworkOriginException();
        }
        return new PrivateNetwork(value);
    }
}
