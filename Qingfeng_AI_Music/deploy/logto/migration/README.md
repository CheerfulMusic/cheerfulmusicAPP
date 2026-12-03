# Logto identity migration

These operator tools prepare batches for a self-hosted Logto tenant that keeps the issuer `https://auth.cheerfulmusic.com/oidc` and each user's original OIDC subject. The website identifies creators using both values. After import, compare the old and new mappings for both `creator_oidc_identity` and `creator_phone_binding` before switching login traffic.

Use Python 3.10 or later. The migration code runs separately from the website. The following checks use generated identities and require only the Python standard library. Run them from this directory.

```sh
python -B -m unittest discover -s management-api-146 -p 'test_*.py'
python -B test_preserved_issuer.py
python -B -m unittest discover -s batch-import-coordinator -p 'test_*.py'
```

The [1.46.0 management API adapter](management-api-146/README.md) creates missing accounts and resumes independently confirmed work from the same frozen export. If an account was created under a different export, the adapter holds it for review. The final import can use a clean target with a single final snapshot. Reusing a populated staging tenant requires an independently verified reconciliation of changes across exports.

### Preparing the import

1. Obtain the complete official archive and its independently verified source tenant, export watermark and manifest. Keep credentials, factors, identity projections and operational SQLite databases in an access-controlled directory outside the repository. Confirm the operator's authority over the intended self-hosted target.
2. Decode the documented archive format in that private environment. Preserve the distinction between a missing field and an explicitly empty value. Record unsupported or ambiguous identities for review. An export that omits users, identity types, factor consumption or final changes needs reconciliation before opening login.
3. Stage all pages of the approved population. Source count, page digests, issuer, physical target and watermark must agree before processing. Persist dispatch intents and inspect the destination after an ambiguous response. An uncertain creation must never be resubmitted merely because a search temporarily returns no rows.
4. Keep the original password digest and account ID where the target supports them. Import TOTP before backup codes. For partially used backup-code sets, require a supported state-preserving method or arrange replacement after authentication. A backup code that was used previously must stay unusable. Verify passkeys against their original relying-party ID. Record unrelated target identities explicitly.
5. At cutover, reconcile the final source population and all changes since staging, then re-read the target. Use `python -B verify_preserved_issuer.py --help` for the independent ownership check. Test sign-in, delivery to a controlled email address and phone, and access to the original creator's works, credits and orders before switching sources of login traffic.
