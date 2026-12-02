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

import com.google.common.base.Throwables;
import com.starrocks.common.Config;
import io.airlift.security.pem.PemReader;
import io.grpc.netty.GrpcSslContexts;
import org.apache.arrow.flight.FlightClient;
import org.apache.arrow.flight.Location;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.util.Optional;

/**
 * TLS for the connections from this FE to the Arrow Flight servers of the BEs and CNs, switched on with
 * {@code arrow_flight_be_ssl_enable}.
 *
 * <p>It is separate from {@link ArrowFlightSqlTlsConfig}, which covers the FE's own server and the connections to other
 * FEs: the BEs can use TLS while the FEs don't, and the other way around. The files are read for every new connection, so
 * the next connection uses a file that was replaced, without a restart of the FE.
 *
 * <p>The FE presents {@code arrow_flight_ssl_cert_file} as its client certificate if it loads with
 * {@code arrow_flight_ssl_key_file}. Otherwise it connects without one, and a BE or CN with
 * {@code arrow_flight_ssl_require_client_auth = true} rejects the connection.
 */
final class ArrowFlightSqlBackendTls {
    private static final Logger LOG = LogManager.getLogger(ArrowFlightSqlBackendTls.class);

    private ArrowFlightSqlBackendTls() {
    }

    static boolean isEnabled() {
        return Config.arrow_flight_be_ssl_enable;
    }

    /**
     * Checks the settings when the FE starts. Logs a warning if this FE has no client certificate for the BEs and CNs.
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
        String problem = clientCertificateProblem();
        if (problem != null) {
            LOG.warn("[ARROW] arrow_flight_be_ssl_enable is true but {}. The FE sends no client certificate to BE/CN, so a " +
                    "BE/CN with arrow_flight_ssl_require_client_auth = true rejects its connections.", problem);
        }
    }

    /** Returns why this FE can't present its certificate as a client certificate, or null if it can. */
    static String clientCertificateProblem() {
        if (!isKeyReadable()) {
            return String.format("arrow_flight_ssl_key_file=[%s] is not a readable file", Config.arrow_flight_ssl_key_file);
        }
        // Load the pair as FlightClient.Builder does
        try {
            GrpcSslContexts.forClient().keyManager(openCertificateChain(), openKey()).build();
            return null;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            return String.format("arrow_flight_ssl_key_file=[%s] does not load with arrow_flight_ssl_cert_file=[%s] as its " +
                            "certificate chain: %s",
                    Config.arrow_flight_ssl_key_file, Config.arrow_flight_ssl_cert_file,
                    Throwables.getRootCause(e).getMessage());
        }
    }

    private static boolean isKeyReadable() {
        File key = new File(Config.arrow_flight_ssl_key_file);
        return key.isFile() && key.canRead();
    }

    private static InputStream openCertificateChain() throws IOException {
        return new ByteArrayInputStream(Files.readAllBytes(Paths.get(Config.arrow_flight_ssl_cert_file)));
    }

    // gRPC reads only PKCS#8 keys, and the setting also allows PKCS#1
    private static InputStream openKey() throws IOException, GeneralSecurityException {
        byte[] key = PemReader.loadPrivateKey(new File(Config.arrow_flight_ssl_key_file), Optional.empty()).getEncoded();
        return new ByteArrayInputStream(ArrowFlightSqlTlsConfig.pem("PRIVATE KEY", key));
    }

    // As for the connections to other FEs: the CA file, or the FE's own certificate file if there is none
    private static String trustedCertFile() {
        return Config.arrow_flight_ssl_ca_cert_file.isEmpty()
                ? Config.arrow_flight_ssl_cert_file : Config.arrow_flight_ssl_ca_cert_file;
    }

    /** Opens a connection to the Arrow Flight server of a BE or CN over TLS, with a client certificate if there is one. */
    static FlightClient newClient(BufferAllocator allocator, String host, int port) throws IOException {
        byte[] trustedCerts = Files.readAllBytes(Paths.get(trustedCertFile()));
        if (isKeyReadable()) {
            // build() loads the pair before it opens a channel. A pair that does not load counts as no key.
            try {
                return newBuilder(allocator, host, port, trustedCerts)
                        .clientCertificate(openCertificateChain(), openKey()).build();
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                LOG.warn("[ARROW] Connecting to {}:{} without a client certificate, since it does not load: {}",
                        host, port, Throwables.getRootCause(e).getMessage());
            }
        }
        return newBuilder(allocator, host, port, trustedCerts).build();
    }

    private static FlightClient.Builder newBuilder(BufferAllocator allocator, String host, int port, byte[] trustedCerts) {
        return FlightClient.builder().allocator(allocator).location(Location.forGrpcTls(host, port))
                .trustedCertificates(new ByteArrayInputStream(trustedCerts));
    }
}
