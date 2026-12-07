# FIPS 140-3 support in StarRocks BE and CN

The StarRocks BE and CN can run in FIPS 140-3 mode using the OpenSSL FIPS Provider 3.1.2, CMVP certificate #4985. Every package ships the provider. The shipped `be.conf` and `cn.conf` set `enable_fips_mode = true`, so FIPS mode is on by default.

## What changes with FIPS mode on by default

A node started from the shipped conf files runs in FIPS mode: a fresh install, the all-in-one image, and the BE and CN images without a ConfigMap. Check these before rolling out, or set `enable_fips_mode = false` to keep the earlier behaviour:

- Kafka routine loads over SASL/GSSAPI need Kerberos tickets and keytabs of type `aes128-cts-hmac-sha256-128` or `aes256-cts-hmac-sha384-192`. `rc4-hmac` fails, and the `aes*-cts-hmac-sha1-96` types are expected to fail. See "Kerberos encryption types".
- The start script writes `conf/fipsmodule.cnf` when it is missing: on the first start, and after an upgrade that changes `fips.so`. `conf/` must be writable at those starts, or the file must exist already (see "Who generates `conf/fipsmodule.cnf`"). A node with a read-only `conf/` and no file refuses to start and says so.
- BEs and CNs check certificates on every AWS SDK connection, including shared-data storage and the BE's own reads and writes to S3. An object store with a private CA needs `aws_sdk_tls_ca_file`. See "Object storage TLS".
- An upgrade that keeps `conf/` keeps the old setting, so upgraded nodes stay in non-FIPS mode while new nodes start in FIPS mode. Set `enable_fips_mode` the same way on every BE and CN, so a routine load doesn't fail only on the tasks that land on some nodes.

## Build

There is no FIPS build option. Every BE package contains the FIPS provider, so the same package serves FIPS and non-FIPS deployments. Deployments that must be FIPS compliant need an x86_64 package. The only Linux environments the certificate lists are Ubuntu 22.04.1 and Debian 11.5 on Intel x86_64 (security policy, Table 3). The build host itself needs no FIPS setup. Compliance depends on where `fips.so` runs, and on it being built exactly as the security policy describes, which `rebuild-thirdparty.sh` does.

```sh
./rebuild-thirdparty.sh                # rebuilds the changed thirdparty libraries and the 3.1.2 FIPS provider
./build.sh --be [--enable-shared-data]
```

`rebuild-thirdparty.sh` skips targets that are already built, so it is safe to re-run. `build.sh` stops with an error if the FIPS provider is missing from thirdparty.

The package includes:

| Path in `output/be` | Purpose |
|---|---|
| `lib/ossl-modules/fips.so` | The validated FIPS provider |
| `lib/openssl-fips/openssl`, `libcrypto.so.3`, `libssl.so.3` | The 3.1.2 `openssl` tool, used once per host to generate `conf/fipsmodule.cnf` |
| `lib/openssl-fips/openssl-fips.cnf` | OpenSSL config that activates the FIPS provider and sets `default_properties = fips=yes` |

All FIPS files ship under `lib/`, so an upgrade that replaces `bin/` and `lib/` brings everything FIPS mode needs. `conf/` holds only per-host files: `be.conf`, `cn.conf` and the generated `fipsmodule.cnf`.

## Enable and disable FIPS mode

FIPS mode is controlled by `enable_fips_mode` in `be.conf` (BE) or `cn.conf` (CN). The setting is read at startup, so a change needs a restart.

| Setting | Default | Meaning |
|---|---|---|
| `enable_fips_mode` | `false` in code, `true` in the shipped conf files | `true` turns FIPS mode on |
| `fips_module_dir` | `${STARROCKS_HOME}/lib/ossl-modules` | Directory that holds `fips.so` |
| `fips_openssl_conf` | `${STARROCKS_HOME}/lib/openssl-fips/openssl-fips.cnf` | OpenSSL config loaded in FIPS mode |

Leave `fips_module_dir` and `fips_openssl_conf` at their defaults unless the package layout is changed.

To enable:

1. Check that `be.conf` or `cn.conf` has `enable_fips_mode = true`. The shipped files do; a conf file kept from an older package may not, and without the line FIPS mode is off.
2. If the object store uses a private CA, set `aws_sdk_tls_ca_file` to a bundle that includes it (see "Object storage TLS"). Otherwise leave it empty to use the host's system CA bundle.
3. Start or restart the node with `bin/start_be.sh` or `bin/start_cn.sh`.
4. On the first start, the start script generates `conf/fipsmodule.cnf` for that host.
5. Check that `be.out` or `cn.out` shows `FIPS mode enabled: OpenSSL FIPS Provider 3.1.2`. The BE prints the line only after the object storage settings pass their check.
6. Check that the node is alive again (`Alive` is `true` in `SHOW BACKENDS` or `SHOW COMPUTE NODES`) before enabling the next node.

To disable, set `enable_fips_mode = false` or remove the line, then restart. `conf/fipsmodule.cnf` can stay; it is not used while FIPS mode is off.

### Who generates `conf/fipsmodule.cnf`

The file holds the HMAC-SHA2-256 reference value that `fips.so` checks itself against on every load. It also holds the settings that section 2.4 of the security policy requires for the approved mode. Section 11.1 makes installation a Cryptographic Officer task "on each platform where it is intended to be used". The start script generates the file only when it is missing, so either workflow works:

- Default: the start script runs `openssl fipsinstall -pedantic` on the first start.
- Security team: before the first start, they check the sha256 of `lib/ossl-modules/fips.so` against the published value, then generate the file themselves on each host:

  ```sh
  LD_LIBRARY_PATH=lib/openssl-fips lib/openssl-fips/openssl fipsinstall \
      -module lib/ossl-modules/fips.so -out conf/fipsmodule.cnf -provider_name fips -pedantic
  ```

In both cases, the step that matters is confirming `fips.so` is the genuine module before the first start. Generating the file adds no assurance on its own.

## Upgrade

Upgrade BE and CN nodes before FE nodes, as for any StarRocks upgrade. On each node:

1. Stop the node and record `sha256sum lib/ossl-modules/fips.so`.
2. Replace `bin/` and `lib/` with the new package. Keep `conf/`. The kept conf decides the mode: without an `enable_fips_mode = true` line the node stays in non-FIPS mode. Make the setting match on every node (see "What changes with FIPS mode on by default").
3. If the sha256 of the new `fips.so` is unchanged, keep `conf/fipsmodule.cnf`. If it changed, check it against the published value for the release, then delete `conf/fipsmodule.cnf`.
4. If the kept `be.conf` or `cn.conf` has `enable_fips_mode = true` and the object store uses a private CA, set `aws_sdk_tls_ca_file` (see "Object storage TLS"). From this release the node checks object storage certificates in FIPS mode, so without it every storage request fails.
5. Start the node and check `be.out` or `cn.out` for `FIPS mode enabled`.
6. Wait until the node is alive again (`Alive` is `true` in `SHOW BACKENDS` or `SHOW COMPUTE NODES`) before moving to the next node.

If step 3 is skipped after `fips.so` changed, the node refuses to start and the start script logs that `fips.so` is newer than `conf/fipsmodule.cnf`.

## Supported

- BE and CN, in both shared-nothing and shared-data deployments.
- One package for both modes. The same binary runs with FIPS mode on or off. With FIPS mode off, the provider is never loaded.
- Same behaviour in both modes. SQL results and on-disk formats don't change when FIPS mode is on. The one exception is Kerberos for Kafka SASL/GSSAPI, which in FIPS mode works only with the RFC 8009 encryption types (see "Kerberos encryption types" below).
- Startup checks. With FIPS mode on, the BE or CN refuses to start, and logs the reason to `be.out` or `cn.out`, when:
  - `fips.so` or the 3.1.2 `openssl` tool is missing, or `fips_module_dir` points elsewhere;
  - `fips.so` is not OpenSSL FIPS Provider 3.1.2, even if it is another validated release;
  - `fips.so` fails its integrity check or self-tests;
  - `conf/fipsmodule.cnf` is missing or was generated for a different `fips.so`;
  - any of `security-checks`, `conditional-errors`, `tls1-prf-ems-check` or `drbg-no-trunc-md` is not 1. Section 2.4 of the security policy requires all four. The integrity MAC covers only `fips.so`, so an edited `fipsmodule.cnf` would otherwise go unnoticed;
  - the random number generator behind `RAND_bytes` is not the FIPS provider's. s2n, the TLS library inside the AWS SDK, can replace it during startup because s2n 1.4.4 can't detect FIPS mode with OpenSSL 3. The BE checks right after the SDK starts, puts OpenSSL's back if needed, and logs that it did.
  - `enable_poco_client_for_aws_sdk` is true, `aws_sdk_tls_ca_file` is set but can't be read, or it is empty and the host has no system CA bundle. See "Object storage TLS" below.

  It never falls back to non-FIPS mode.
- A successful start logs `FIPS mode enabled: OpenSSL FIPS Provider 3.1.2`. `enable_fips_mode` appears in `information_schema.be_configs`.

### Object storage TLS

Shared-data storage goes through starlet, a prebuilt library from upstream StarRocks. Starlet turns certificate checks off for every https S3 endpoint it connects to, so a CN would accept any server certificate, including one issued for another hostname. Starlet has no setting to change this.

With FIPS mode on, the BE fixes this at startup. Starlet builds its HTTP clients through the AWS SDK's global client factory, so the BE installs its own factory there. That factory turns certificate and hostname checks on for every AWS SDK client in the process, and there is no setting to turn them off. With FIPS mode off, nothing changes: starlet still skips the checks.

| Setting | Default | Meaning |
|---|---|---|
| `aws_sdk_tls_ca_file` | empty | Used in FIPS mode only. The CA bundle that object storage certificates are checked against, replacing any bundle a client names. Empty means the host's system CA bundle, found at startup. Startup only checks that the file is a readable regular file. curl may cache the CA store, so restart the node after replacing the file. When set, it must hold every CA the node needs: the private CA of the object store, and the public CAs if the node also reaches AWS endpoints such as S3 or STS. curl also reads the hashed CA directory it was built with, `/etc/ssl/certs`, which on Debian and Ubuntu holds the public CAs, so those stay trusted there as well. On UBI that directory has no hashed entries and adds nothing. |

When `aws_sdk_tls_ca_file` is empty, the BE takes the first readable file of `/etc/ssl/certs/ca-certificates.crt` (Debian, Ubuntu), `/etc/pki/tls/certs/ca-bundle.crt` (RHEL, UBI, Fedora), `/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem` (RHEL 7, CentOS), `/etc/ssl/ca-bundle.pem` (openSUSE) and `/etc/ssl/cert.pem` (Alpine), and writes it back to the setting, so `information_schema.be_configs` shows the file in use. The BE never uses curl's own default bundle path, because it is fixed when curl is built and names the build host's path, which UBI images don't have. The stock Docker images need no extra setting: the Ubuntu images get `ca-certificates` as a package dependency and UBI ships `/etc/pki/tls/certs/ca-bundle.crt`. With the setting empty, the node trusts every CA in the OS bundle; set it to a smaller bundle if the security team wants a narrower trust list. In FIPS mode the BE refuses to start if the setting names a file it can't read, or is empty and none of those files exists. The check doesn't look inside the file. A shared-data cluster whose object store uses a self-signed or private-CA certificate needs `aws_sdk_tls_ca_file` pointing at a bundle that includes that CA, or its CNs start but every storage request fails with curl error 60.

The Poco HTTP client (`enable_poco_client_for_aws_sdk`) ignores the CA setting and doesn't check certificates the same way, so FIPS mode refuses it.

This covers only connections made through the AWS SDK. Starlet's Azure Blob, ADLS2 and GCS backends use their own SDKs. Starlet doesn't appear to change the Azure SDK's default, which checks certificates, but we haven't tested Azure or GCS. The BE's Elasticsearch scans over https don't check certificates at all; see "Non-compliant, and why we keep it".

## Compliant

These run on FIPS-approved algorithms inside the validated module when FIPS mode is on.

| Function | Algorithm |
|---|---|
| SQL `sha2`, `sha224`, `sha256`, `sha384`, `sha512` | SHA-2 |
| SQL `encode_fingerprint_sha256` | SHA-256 |
| Shared-data filesystem cache key | SHA-256 |
| Clone and replication duplicate-file checks | SHA-256 |
| S3 request signing (SigV4) | SHA-256, HMAC-SHA256 |
| LLM function result cache key | SHA-256 |
| Encryption at rest | AES-CTR, AES-GCM key wrap, approved random number generator |
| TLS (brpc, curl, cloud SDKs) | Approved cipher suites only. These libraries share the same OpenSSL library context, so the FIPS default applies to them. Not yet verified end to end. |
| Kerberos for Kafka SASL/GSSAPI (routine load) | `aes128-cts-hmac-sha256-128` and `aes256-cts-hmac-sha384-192` (RFC 8009): AES-CBC-CTS, HMAC-SHA2, SP 800-108 KDF. krb5 is built with `--with-crypto-impl=openssl`, so these run in the validated module. Not yet verified end to end. |

## Non-compliant, and why we keep it

These use algorithms or methods that FIPS doesn't approve. They stay enabled so that the same SQL and the same data work with FIPS mode on and off.

| Function | Why it is non-compliant | Why it is kept |
|---|---|---|
| SQL `md5`, `md5sum`, `md5sum_numeric` | MD5 is not approved. | Users expect MD5 output. It is a compatibility function and makes no security claim. |
| Small files and UDF jars downloaded from the FE | Checked with MD5. | The FE sends an MD5 checksum. Changing it would change the FE and the FE to BE protocol. It detects corruption and makes no security claim. |
| Backup and restore snapshots | Checked with MD5. | Backup repositories store MD5 checksums. Changing it would break restores of existing backups. It detects corruption and makes no security claim. |
| S3 `Content-MD5` (for example on `DeleteObjects`) | MD5 is not approved. | The S3 API requires it for some requests. StarRocks replaces the AWS SDK's MD5 with its own, because the SDK's version fails in FIPS mode without reporting an error. It detects corruption and makes no security claim. |
| SQL `sm3` | SM3 is not approved. It is StarRocks' own code and doesn't use the validated module. | Compatibility. It makes no security claim. |
| SQL `aes_encrypt`, `aes_decrypt` | The AES cipher runs in the validated module, but the key is derived from the user's key by XOR folding, which is not an approved key derivation. The IV is zero or supplied by the caller, which doesn't meet SP 800-38D for GCM. | MySQL compatibility: existing data encrypted with these functions must still decrypt. |
| Elasticsearch external tables and catalogs over https (`es.net.ssl = true`) | The BE turns off certificate and hostname checks on these connections, in both modes (`trust_all_ssl()` in `be/src/exec/es/es_scan_reader.cpp`). The connection runs in the validated module, but the BE accepts any server certificate, so it can't tell whether it is talking to the real Elasticsearch server. | Not a deliberate choice: existing behaviour that FIPS mode doesn't change yet. Until it is fixed, deployments that need a strict claim must not use Elasticsearch over https. |
| MySQL external tables (`ENGINE=MYSQL`), read and write | The BE logs in to the external MySQL server through mariadb-connector-c 3.1.14 with `mysql_native_password`. That scheme hashes the password with SHA-1 in the connector's own code, outside the validated module. The connection doesn't use TLS. | Existing external tables keep working with FIPS mode on. Deployments that need a compliant path should use a JDBC catalog instead. The JDBC driver runs in the JVM, which this document doesn't cover. |

In FIPS mode, MD5 is available only where the code asks for it explicitly. Any other use of MD5 is refused, so a new MD5 use can't slip in unnoticed.

### Kerberos encryption types

The BE uses MIT krb5 1.21.3 only through Kafka SASL/GSSAPI. With FIPS mode on, the encryption type of the Kafka service ticket and the keytab decides whether login works:

| Encryption type | FIPS mode |
|---|---|
| `aes128-cts-hmac-sha256-128`, `aes256-cts-hmac-sha384-192` | Works, inside the validated module. |
| `aes128-cts-hmac-sha1-96`, `aes256-cts-hmac-sha1-96` | Expected to fail. Their key derivation (RFC 3961) is not in the validated module, so krb5 can't fetch it. Not yet tested. |
| `rc4-hmac` and older | Fail. They need MD5, MD4 or RC4. |

A KDC that can't issue the RFC 8009 types can't serve Kafka GSSAPI to a FIPS node. We believe this includes Active Directory, but haven't confirmed it. With FIPS mode off, every type works as before.

krb5 takes random bytes straight from the kernel's `getrandom()`. The module's approved random number generator is never used for them, so session subkeys generated by the BE come from outside the module.

### Compliance position

The claim is that every security function in the BE and CN uses an approved algorithm from the validated module. There are two exceptions: the login to the external server for MySQL external tables, and Elasticsearch scans over https, where the BE doesn't check the server certificate. The other non-compliant items above either make no security claim or are user-requested functions kept for compatibility.

A smaller gap is the random source for Kerberos subkeys, described above. The compliance owner decides whether it is acceptable.

MySQL external tables are the clearest gap. The password scramble is a security function, so the no-security-claim argument doesn't apply. FIPS mode doesn't block these tables today. A deployment that needs a strict claim must not use them, and the compliance owner must confirm that.

Elasticsearch over https is a similar gap. The cipher runs in the validated module, but without a certificate check the BE can't authenticate the server it sends credentials and queries to. This applies to the BE scan only: the FE's Elasticsearch client, which reads metadata, checks the certificate with the JVM's trust store. FIPS mode doesn't block these scans today. A deployment that needs a strict claim must not use Elasticsearch external tables or catalogs over https.

For MD5 and SM3, we are moderately confident this fits the FIPS 140-3 Implementation Guidance on non-approved algorithms used with no security claim (IG 2.4.A). `aes_encrypt` and `aes_decrypt` are the weaker case: they are encryption whose key handling is not approved. A compliance owner must confirm both before FIPS compliance is stated to a customer. If a deployment needs every encryption path to be approved, these two functions must be disabled for it; today they can't be disabled separately.

## Requirements to stay compliant

- Deploy on x86_64 Linux. The certificate lists no OS other than Ubuntu 22.04.1 and Debian 11.5 for Linux. The customer's compliance owner decides whether another OS is acceptable.
- The certificate lists gcc 11.2.0 for Ubuntu 22.04.1, and the dev-env image builds `fips.so` with a newer gcc. The security policy gives build steps but no required compiler version. Record the compiler used in the release notes in case an auditor asks.
- Don't modify, strip or rebuild `lib/ossl-modules/fips.so`. It must stay byte-identical to the module built from the OpenSSL 3.1.2 source with `./Configure enable-fips` and no other options.
- Generate `conf/fipsmodule.cnf` on each host, as section 11.1 of the security policy and the OpenSSL 3.1.2 `README-FIPS.md` require, either on first start or by the security team. OpenSSL's explicit ban on copying the file applies to 3.0. A 3.0 file carries an `install-status` entry that skips the self-tests. The 3.1.2 file generated with `-pedantic` has none, so the self-tests run on every load. Whether copying the file or mounting it from a Kubernetes ConfigMap is acceptable is for the compliance owner to decide. With the default workflow, `conf/` must be writable whenever the file is missing.
- The start script never regenerates `conf/fipsmodule.cnf`, because that would give a modified `fips.so` a valid integrity MAC. After a deliberate upgrade of `fips.so`, delete `conf/fipsmodule.cnf` before starting.

## References

- [CMVP #4985 security policy](https://csrc.nist.gov/CSRC/media/projects/cryptographic-module-validation-program/documents/security-policies/140sp4985.pdf): sections 2.4, 5.1, 11.1 and Table 3
- [OpenSSL 3.1.2 README-FIPS.md](https://github.com/openssl/openssl/blob/openssl-3.1.2/README-FIPS.md)
- [openssl-fipsinstall(1)](https://docs.openssl.org/3.1/man1/openssl-fipsinstall/)
