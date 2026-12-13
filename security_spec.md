# RemoteLink Security Specification (Phase 0 TDD)

## 1. Data Invariants
1. **User Isolation**: `/users/{userId}` can only be read or written by the authenticated, email-verified user whose `request.auth.uid == userId`.
2. **Unique Host Registration & Ownership**: A `/hosts/{hostId}` document requires a 9-digit numeric `hostId`, `ownerUid == request.auth.uid`, and cannot be modified or deleted by any other user. Listing `/hosts` is strictly scoped to `resource.data.ownerUid == request.auth.uid` to prevent Host ID enumeration.
3. **Host-Approved Sessions**: A `/sessions/{sessionId}` document can only be created when the target `/hosts/{hostId}` exists, is online (`online == true`), and its `ownerUid` matches `hostUid`, with `controllerUid == request.auth.uid` and initial `status == 'pending'`.
4. **Role-Separated Signaling**: Only `hostUid` may transition a session from `'pending'` to `'approved'` or `'rejected'`, or write `offerSdp`. Only `controllerUid` may write `answerSdp`. Neither party can hijack the other's role or impersonate their UID.
5. **Terminal State Locking**: Once a session reaches `'rejected'`, `'ended'`, or `'expired'`, no further updates are permitted on the session document or its `/iceCandidates` subcollection.
6. **Temporal & Volumetric Integrity**: All `createdAt` and `updatedAt` timestamps must equal `request.time`. All strings and IDs are bounded by explicit `.size()` and regex checks.

## 2. The "Dirty Dozen" Adversarial Payloads
1. **Unverified Email Bypass**: Creating a host or session when `request.auth.token.email_verified == false`. -> `PERMISSION_DENIED`
2. **Owner UID Spoofing on Host**: Creating `/hosts/123456789` with `ownerUid: "victim_uid"`. -> `PERMISSION_DENIED`
3. **Host ID Enumeration (List Scraping)**: Calling `getDocs(collection(db, "hosts"))` without `where("ownerUid", "==", uid)`. -> `PERMISSION_DENIED`
4. **Shadow Field Injection**: Creating a session with an extra field `{ isAutoApproved: true }`. -> `PERMISSION_DENIED`
5. **Self-Approval Shortcut**: Controller creating a session with `status: "approved"` or `"active"` instead of `"pending"`. -> `PERMISSION_DENIED`
6. **Controller Approving Own Request**: Controller updating `status` from `"pending"` to `"approved"`. -> `PERMISSION_DENIED`
7. **Orphan / Offline Host Session**: Controller creating a session targeting a non-existent or `online: false` Host ID. -> `PERMISSION_DENIED`
8. **Host UID Spoofing in Session**: Controller creating a session where `hostUid` does not match `hosts/{hostId}.ownerUid`. -> `PERMISSION_DENIED`
9. **Terminal State Resurrection**: Updating a session whose `status` is `"ended"` or `"rejected"` back to `"active"`. -> `PERMISSION_DENIED`
10. **Answer/Offer Cross-Role Tampering**: Controller attempting to overwrite `offerSdp`, or Host attempting to overwrite `answerSdp`. -> `PERMISSION_DENIED`
11. **Timestamp Forgery**: Setting `createdAt` or `updatedAt` to a past/future client timestamp instead of `serverTimestamp()`. -> `PERMISSION_DENIED`
12. **Subcollection ICE Poisoning**: Third-party user (neither `hostUid` nor `controllerUid`) reading or writing `/sessions/{sessionId}/iceCandidates/{id}`, or writing to an ended session. -> `PERMISSION_DENIED`
