[//]: # (SPDX-License-Identifier: CC-BY-4.0)
# Security Policy

## Demo and Interoperability Scope Only

`multipaz-utopia`—including all services under [`organizations/`](organizations/)
and the reference/demo servers under [`legacy/`](legacy/)—consists solely of
fictional demonstration, testing, and interoperability services.

- **No security guarantees:** These services are not hardened for real-world
  exposure and carry no security guarantees.
- **Not for production:** Do not deploy services from this repository in
  production environments or use them to protect real user data or credentials.
- **Out of scope for security advisories and CVEs:** Vulnerability reports
  targeting the demo/reference services in this repository are out of scope for
  Multipaz security advisories and CVE assignment. Regular bugs or improvements
  may be filed as standard GitHub issues.

## Reporting Core SDK Vulnerabilities

If you believe you have found a security vulnerability in the core Multipaz SDK
libraries (`org.multipaz:multipaz` and related published SDK artifacts), please
report it through the core repository's security advisory process:

- https://github.com/openwallet-foundation/multipaz/security/advisories
