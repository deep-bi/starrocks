// Copyright 2021-present StarRocks, Inc. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.starrocks.service.arrow.flight.sql;

import com.starrocks.common.Config;
import org.apache.arrow.flight.FlightClient;
import org.apache.arrow.flight.Location;
import org.apache.arrow.memory.BufferAllocator;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * TLS for the connections from this FE to the Arrow Flight servers of the BEs and CNs, switched on with
 * {@code arrow_flight_be_ssl_enable}.
 *
 * <p>It is separate from {@link ArrowFlightSqlTlsConfig}, which covers the FE's own server and the connections to other
 * FEs: the BEs can use TLS while the FEs don't, and the other way around. The files are read for every new connection, so
 * the next connection uses a file that was replaced, without a restart of the FE.
 */
final class ArrowFlightSqlBackendTls {
    private ArrowFlightSqlBackendTls() {
    }

    static boolean isEnabled() {
        return Config.arrow_flight_be_ssl_enable;
    }

    /**
     * Checks the settings when the FE starts.
     *
     * @throws IllegalArgumentException if there is no file with the certificates to trust
     */
    static void checkConfig() {
        if (!new File(trustedCertFile()).isFile()) {
            throw new IllegalArgumentException(String.format(
                    "arrow_flight_be_ssl_enable is true but %s=[%s] does not point to a readable PEM file.",
                    Config.arrow_flight_ssl_ca_cert_file.isEmpty()
                            ? "arrow_flight_ssl_cert_file" : "arrow_flight_ssl_ca_cert_file",
                    trustedCertFile()));
        }
    }

    // As for the connections to other FEs: the CA file, or the FE's own certificate file if there is none
    private static String trustedCertFile() {
        return Config.arrow_flight_ssl_ca_cert_file.isEmpty()
                ? Config.arrow_flight_ssl_cert_file : Config.arrow_flight_ssl_ca_cert_file;
    }

    /** Opens a connection to the Arrow Flight server of a BE or CN over TLS. */
    static FlightClient newClient(BufferAllocator allocator, String host, int port) throws IOException {
        byte[] trustedCerts = Files.readAllBytes(Paths.get(trustedCertFile()));
        return FlightClient.builder().allocator(allocator).location(Location.forGrpcTls(host, port))
                .trustedCertificates(new ByteArrayInputStream(trustedCerts)).build();
    }
}
