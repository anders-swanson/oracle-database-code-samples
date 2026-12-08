#!/usr/bin/env bash
set -euo pipefail

keytool="$ORACLE_HOME/jdk/bin/keytool"
password=changeit
wallet=/tls/database
work=$(mktemp -d /tls/.setup.XXXXXX)
trap 'rm -rf "$work"' EXIT

if [[ ! -s /tls/keycloak.p12 ]]; then
    "$keytool" -genkeypair -alias keycloak -keyalg RSA -keysize 2048 -validity 365 \
        -dname CN=keycloak -ext SAN=dns:keycloak,dns:localhost -ext BC:critical=ca:true \
        -storetype PKCS12 -storepass "$password" -keystore "$work/keycloak.p12"
    chown 1000:0 "$work/keycloak.p12"
    chmod 600 "$work/keycloak.p12"
    mv "$work/keycloak.p12" /tls/keycloak.p12
fi

if [[ ! -d "$wallet" ]]; then
    wallet_password=LocalWallet12345
    mkdir "$work/database"
    orapki wallet create -wallet "$work/database" -pwd "$wallet_password" -auto_login
    orapki wallet add -wallet "$work/database" -dn CN=localhost -keysize 2048 \
        -self_signed -validity 365 -pwd "$wallet_password"
    orapki wallet export -wallet "$work/database" -dn CN=localhost \
        -cert "$work/database/database.crt" -pwd "$wallet_password"
    chown -R oracle:oinstall "$work/database"
    chmod 700 "$work/database"
    mv "$work/database" "$wallet"
fi

# Keep the image's TCP and IPC endpoints and add TCPS before the listener starts.
mkdir "$work/network"
cp "$ORACLE_HOME"/network/admin/{listener,sqlnet,tnsnames}.ora "$work/network"
sed -i '/(PROTOCOL = TCP)/a\      (ADDRESS = (PROTOCOL = TCPS)(HOST=)(PORT = 2484))' "$work/network/listener.ora"
for file in listener.ora sqlnet.ora; do
    cat >> "$work/network/$file" <<CONFIG

WALLET_LOCATION = (SOURCE=(METHOD=FILE)(METHOD_DATA=(DIRECTORY=$wallet)))
SSL_CLIENT_AUTHENTICATION = FALSE
CONFIG
done
mkdir -p /tls/network
mv "$work/network/"*.ora /tls/network/

"$keytool" -exportcert -rfc -alias keycloak -storepass "$password" \
    -keystore /tls/keycloak.p12 -file "$work/keycloak.crt"
# Publish the OS trust bundle that Oracle AI Database uses to fetch Keycloak's signing keys.
install -m 644 "$work/keycloak.crt" /etc/pki/ca-trust/source/anchors/jdbc-keycloak.crt
update-ca-trust

"$keytool" -importcert -noprompt -alias keycloak -file "$work/keycloak.crt" \
    -storetype PKCS12 -storepass "$password" -keystore "$work/truststore.p12"
"$keytool" -importcert -noprompt -alias database -file "$wallet/database.crt" \
    -storepass "$password" -keystore "$work/truststore.p12"

install -m 644 "$work/keycloak.crt" "$work/truststore.p12" /output
# Docker can create the bind mount as root. Let the checkout owner remove its generated files.
chown --reference=/setup.sh /output /output/keycloak.crt /output/truststore.p12
