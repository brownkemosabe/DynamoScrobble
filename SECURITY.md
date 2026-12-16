# Security Policy

Please report vulnerabilities privately through GitHub: Security tab > "Report a vulnerability" on this repository. Do not open a public issue for security problems.

Notes for reviewers:
- Release APKs are currently debug-signed (pre-1.0). Verify the SHA-256 shown on the GitHub release page.
- Credentials (ListenBrainz token, Last.fm and Discogs keys) are stored with Android Keystore AES-GCM and are excluded from backups.
- The in-app updater only downloads HTTPS assets from GitHub hosts and relies on Android's package installer to verify the signature.
