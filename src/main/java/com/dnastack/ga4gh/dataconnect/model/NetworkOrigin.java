package com.dnastack.ga4gh.dataconnect.model;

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

    /** From the private network {@code id}. */
    record PrivateNetwork(String id) implements NetworkOrigin {
        public PrivateNetwork {
            if (id == null || id.isBlank() || NO_PRIVATE_NETWORK_HEADER_VALUE.equals(id)) {
                throw new IllegalArgumentException("[%s] is not a private network id".formatted(id));
            }
        }
    }

    /** The origin a {@value #HEADER} header value names; an absent or blank value names no private network. */
    static NetworkOrigin fromHeader(String headerValue) {
        return headerValue == null || headerValue.isBlank() || NO_PRIVATE_NETWORK_HEADER_VALUE.equals(headerValue)
            ? NO_PRIVATE_NETWORK
            : new PrivateNetwork(headerValue);
    }
}
