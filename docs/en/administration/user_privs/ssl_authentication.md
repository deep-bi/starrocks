---
displayed_sidebar: docs
sidebar_position: 40
keywords: ['ssl', 'tls']
description: "From v3.4.1 onwards, StarRocks supports secure connections encrypted by SSL."
---

# SSL Authentication

From v3.4.1 onwards, StarRocks supports secure connections encrypted by SSL. Unlike the traditional cleartext connections to DBMS, SSL connections provide endpoint verification and data encryption to ensure that the data transmitted between clients and StarRocks cannot be read by unauthorized users.

## Enable SSL authentication

### Configure FE nodes

To enable SSL authentication in StarRocks, configure the following parameters in the FE configuration file **fe.conf**:

- `ssl_keystore_location`: Specifies the path to the keystore file that stores the SSL certificate and key.
- `ssl_keystore_type`: The keystore type. It must be `BCFKS`, which is the default.
- `ssl_keystore_provider`: Not supported in this FIPS build. The FE refuses to start when it is set.
- `ssl_keystore_password`: The password for accessing the keystore file. StarRocks requires this password to read the keystore file.
- `ssl_key_password`: The password for accessing the key. StarRocks requires this password to retrieve the key from the keystore.
- `ssl_truststore_location`: Specifies the path to the truststore file. This parameter is optional.
- `ssl_truststore_type`: The truststore type for MySQL SSL: `BCFKS`, `JKS` (default) or `PEM`. The truststore must hold certificates only.
- `ssl_truststore_provider`: Not supported in this FIPS build. The FE refuses to start when it is set.
- `ssl_truststore_password`: The password for accessing the truststore file. This parameter is required for `BCFKS` and `JKS` truststores. `PEM` does not need it.
- `ssl_security_provider_class`: Not supported in this FIPS build. The FE refuses to start when it is set.
- `ssl_security_provider_name`: Not supported in this FIPS build. The FE refuses to start when it is set.
- `ssl_security_provider_path`: Not supported in this FIPS build. The FE refuses to start when it is set.
- `ssl_force_secure_transport`: Whether to force SSL authentication. Default value: `FALSE`. If this item is set to `TRUE`, the system will reject connections that are not encrypted with SSL.

Example:

```Properties
ssl_keystore_location = // Path to the keystore file  
ssl_keystore_type = BCFKS
ssl_keystore_password = // Password for the keystore file  
ssl_key_password = // Password for accessing the key  
```

The FE always reads the stores with the bundled Bouncy Castle FIPS provider, so no provider settings are needed. For example:

```Properties
ssl_keystore_location = /path/to/starrocks-keystore.bcfks
ssl_keystore_type = BCFKS
ssl_keystore_password = // Password for the keystore file
ssl_key_password = // Password for accessing the key

ssl_truststore_location = /path/to/starrocks-truststore.bcfks
ssl_truststore_type = BCFKS
ssl_truststore_password = // Password for the truststore file
```

### Generate SSL certificate

In a production environment, it is recommended to use certificates provided by certificate authorities.

In a development environment, you can generate a custom SSL certificate. Use the following command to generate an SSL certificate:

```Bash
keytool -genkeypair -alias starrocks \
    -keypass <ssl_key_password> \
    -keyalg RSA -keysize 2048 -validity 365 \
    -keystore <ssl_keystore_location> \
    -storetype BCFKS \
    -storepass <ssl_keystore_password> \
    -providerclass org.bouncycastle.jcajce.provider.BouncyCastleFipsProvider \
    -providerpath $STARROCKS_HOME/lib/bc-fips-2.1.1.jar
```

Parameters:

- `-keypass`: The key password, corresponding to `ssl_key_password` in  **fe.conf**.
- `-storepass`: The keystore file password, corresponding to `ssl_keystore_password` in  **fe.conf**.
- `-keystore`: The storage path of the keystore file, corresponding to `ssl_keystore_location` in  **fe.conf**.
- `-storetype`: The keystore type. The FE accepts only `BCFKS`, which `keytool` writes through the Bouncy Castle FIPS provider shipped with the FE.

RSA keys must be at least 2048 bits. The FIPS module policy also calls for store and key passwords of at least 14 characters. The FE does not check their length.

### Enable SSL on client

StarRocks is compatible with the MySQL protocol. For MySQL clients, SSL authentication is enabled by default.

For JDBC connections, add the following options:

```Properties
useSSL=true
verifyServerCertificate=false
```

## Disable SSL authentication

To disable SSL authentication, follow these steps:

- **MySQL client**: Add the option `--ssl-mode=DISABLED`.
- **JDBC**: Remove `useSSL=true` and `verifyServerCertificate=false`.

## LDAP authentication

See [Authentication methods](./authentication/ldap_authentication.md) for detailed instructions on enabling LDAP authentication.

For JDBC connections, since StarRocks supports SSL authentication, you do not need to customize `AuthPlugin`. You can use the built-in `MysqlClearPasswordPlugin`.

- When using JDBC 5 with LDAP authentication, configure the following settings:

  ```Properties
  authenticationPlugins: com.mysql.jdbc.authentication.MysqlClearPasswordPlugin
  defaultAuthenticationPlugin: com.mysql.jdbc.authentication.MysqlClearPasswordPlugin
  disabledAuthenticationPlugins: com.mysql.jdbc.authentication.MysqlNativePasswordPlugin
  ```

- When using JDBC 8 with LDAP authentication, configure the following settings:

  ```Properties
  authenticationPlugins: com.mysql.cj.protocol.a.authentication.MysqlClearPasswordPlugin
  defaultAuthenticationPlugin: com.mysql.cj.protocol.a.authentication.MysqlClearPasswordPlugin
  disabledAuthenticationPlugins: com.mysql.cj.protocol.a.authentication.MysqlNativePasswordPlugin
  ```

## FAQ

#### Q1: When I connect to StarRocks using DBeaver, an error is returned "Unable to load authentication plugin 'mysql_native_password'"

A: You need to upgrade JDBC 5 to version 5.1.46 or later.
