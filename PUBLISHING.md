# Maven Central publication

This repository publishes `com.tiledrive:tiledrive-android` through the Sonatype Central Portal Publisher API. Uploads stay user-managed: Gradle sends a deployment, then a publisher validates and releases it at [https://central.sonatype.com/publishing/deployments](https://central.sonatype.com/publishing/deployments).

Do not put tokens, passwords, or private keys in this repository, in the project `gradle.properties`, or in chat.

## Credentials

Central Portal publishing needs two secrets:

1. A Central Portal user token from [https://central.sonatype.com/usertoken](https://central.sonatype.com/usertoken). Use the generated username and password, not the account login.
2. An ASCII-armored GPG private key and its passphrase.

Preferred method: keep the Central Portal token in the user Gradle properties file, and load the signing key from a protected file in the release shell. That user file is outside this repository and must not be copied into Git.

`%USERPROFILE%\.gradle\gradle.properties`:

```properties
mavenCentralUsername=TOKEN_USERNAME
mavenCentralPassword=TOKEN_PASSWORD
```

Release shell:

```powershell
$env:SIGNING_KEY = Get-Content -Raw "$env:USERPROFILE\secure\tiledrive-central-signing-key.asc"
$env:SIGNING_PASSWORD = Read-Host -AsSecureString "Signing key passphrase" | ForEach-Object {
  [Runtime.InteropServices.Marshal]::PtrToStringAuto(
    [Runtime.InteropServices.Marshal]::SecureStringToBSTR($_)
  )
}
```

Keep the armored private key in a file readable only by the publishing account. Do not commit that file. Enter the passphrase in the shell; do not put it in Git, chat, or command history.

Equivalent environment variables for the token:

- `ORG_GRADLE_PROJECT_mavenCentralUsername`
- `ORG_GRADLE_PROJECT_mavenCentralPassword`

Equivalent signing properties:

- `signingKey` or `SIGNING_KEY`
- `signingPassword` or `SIGNING_PASSWORD`

The build also accepts `signingInMemoryKey` and `signingInMemoryKeyPassword`. If the armored key is stored in a properties file, write it as a single line with `\n` escapes.

## GPG key

The release signing key is `TileDrive <hello@tiledrive.com>`:

`8AF5 1676 F3B4 7BC6 574D  1F82 0F06 9F4C 5346 E3CC`

Maven Central requires that public key to be retrievable from a keyserver. Confirm it before uploading a deployment:

```powershell
gpg --keyserver hkps://keyserver.ubuntu.com --recv-keys 8AF51676F3B47BC6574D1F820F069F4C5346E3CC
```

## Local verification

```powershell
.\gradlew.bat :tiledrive:testReleaseUnitTest :tiledrive:assembleRelease :tiledrive:publishReleasePublicationToMavenLocal
```

This builds the AAR, sources JAR, and Javadoc JAR and installs them in the local Maven repository. The `verifyPublishedDependencies` task runs first and fails the build if a required dependency is missing from the published POM or Gradle metadata. It does not upload to Central Portal.

## Stage signed artifacts locally

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\stage-signed-release.ps1
```

The script asks for the signing key passphrase, runs the unit tests, and writes the signed artifacts to `tiledrive\build\staging`. It uploads nothing. Central Portal receives a fresh build from the upload command below.

## Upload for manual validation

After the user token, signing key, and published public key are in place:

```powershell
.\gradlew.bat publishAggregationToCentralPortal
```

That command uploads a `USER_MANAGED` deployment. It does not release the artifact to Maven Central.

Then:

1. Open [https://central.sonatype.com/publishing/deployments](https://central.sonatype.com/publishing/deployments).
2. Wait until the `com.tiledrive:tiledrive-android:0.2.0` deployment is `VALIDATED`.
3. Inspect the AAR, sources, Javadoc, POM, checksums, and signatures.
4. Click **Publish** only after that review.

If validation fails, drop the deployment in Central Portal, fix the reported issue, and upload again.
