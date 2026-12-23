# Security Policy

## Supported versions

Security fixes are applied to the latest release only. Older builds are not
maintained.

| Version         | Supported |
| --------------- | --------- |
| 1.4.x           | Yes       |
| 1.3.x and older | No        |

## Reporting a vulnerability

Do not open a public issue for a security problem. Use the repository's
**Security** tab and choose **Report a vulnerability** to open a private
advisory visible only to the maintainers. Include the affected version, the
steps that reproduce the problem, and the impact you observed.

Expect an acknowledgement within seven days. Please allow time for a fix to be
released before any public disclosure.

## Signing key and release integrity

Release APKs are signed with a private key that is never stored in this
repository. Only the maintainers hold it, and every published build is signed
with the same key so that updates can be verified against the previous install.

The signing keystore, its passwords, and the local `release.properties` file are
excluded by `.gitignore` and are supplied to CI through encrypted repository
secrets. If you believe the signing key has been exposed, report it privately
through the advisory link above rather than in a public issue.

Published releases include a `SHA256SUMS.txt` file. Verify a download before
installing it:

```sh
sha256sum -c SHA256SUMS.txt
```

## Scope

This policy covers the SupaFile application and the build and release
configuration in this repository. It does not cover third-party libraries, which
should be reported to their own maintainers, or the Android platform itself.
