# Publishing a release

The release is an Android AAR, its POM, Gradle module metadata, Kotlin sources
and a Dokka HTML archive with the `javadoc` classifier. The local Maven repository
and the Central ZIP use the same release publication. The AAR and both JARs
include the [MIT notice](LICENSE).

## One-time setup

1. Verify the [namespace](https://central.sonatype.org/register/namespace/)
   `io.vergegroup` (the reverse of `vergegroup.io`) in the Central Portal or get
   publisher access from its owner. This is the existing Gradle group. If access
   is unavailable, choose a verified group and update the Central example before
   tagging. Kotlin imports and the existing Git tag can stay unchanged.
2. Use a dedicated, passphrase-protected OpenPGP signing key. Publish the
   [public key](https://central.sonatype.org/publish/requirements/gpg/) to a
   supported keyserver and confirm it is retrievable by fingerprint.
3. For GitHub Actions, create the `maven-central` environment, restrict deployments
   to protected release tags and require a reviewer. Set these environment secrets:

   | Secret | Value |
   | --- | --- |
   | `CENTRAL_SIGNING_KEY` | ASCII-armored private key, including headers and line breaks |
   | `CENTRAL_SIGNING_PASSWORD` | Signing key passphrase |
   | `CENTRAL_USERNAME` | Username from a [Central user token](https://central.sonatype.org/publish/generate-portal-token/) |
   | `CENTRAL_PASSWORD` | Password from that token |

Keep credentials out of Git, Gradle command-line arguments and build logs.
Ordinary CI uses a disposable key and never contacts the publishing API.

## Stage a release

1. Set a new version in `containerization/build.gradle.kts` and update the
   dependency example. Run `./gradlew clean test lintDebug assembleRelease`.
   Check the POM and local AAR with `./gradlew publishReleasePublicationToBuildRepository`.
2. Once reviewed and merged, tag the exact commit with that version (e.g. `0.1.1`,
   without a `v` prefix). Keep the existing `0.1.0` source tag intact.
3. Run **Stage on Maven Central** from that tag. With the GitHub CLI, use
   `gh workflow run central.yml --ref 0.1.1`. The workflow tests the release,
   verifies the tag, signs offline, checks the ZIP and uploads it as
   [USER_MANAGED](https://central.sonatype.org/publish/publish-portal-api/).
   The job summary records the deployment ID. If validation times out, check
   the existing deployment before retrying.
4. Review the validated deployment in the [Central Portal](https://central.sonatype.com/publishing/deployments).
   Select **Publish** only after verifying the coordinates, contents and license.
   A published version cannot be replaced. Confirm a clean consumer can resolve
   the new version from Maven Central before changing the README availability notice.

## Local alternative

On the release tag, supply only the two signing variables from a secret manager.
Use JDK 21, Android SDK 36 and Python 3.9 or later.

```sh
./gradlew --no-daemon --no-configuration-cache clean centralBundle
python3 scripts/check-central-bundle.py containerization/build/central/*-central.zip
```

The check inspects the POM, archive layout, payloads, signature headers and
checksums. Verify the detached signatures with GnuPG against your public key
before [uploading the ZIP](https://central.sonatype.org/publish/publish-portal-upload/).

```sh
unpacked="$(mktemp -d)"
unzip -q containerization/build/central/*-central.zip -d "$unpacked"
find "$unpacked" -name '*.asc' -exec sh -ec '
  for signature do
    gpg --verify "$signature" "${signature%.asc}"
  done
' sh {} +
```

The Gradle tasks write only to `containerization/build/` and never upload to Central.
Use either the workflow or the local upload for a given release.
