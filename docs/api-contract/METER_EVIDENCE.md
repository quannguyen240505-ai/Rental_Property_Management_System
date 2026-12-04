# Meter-reading evidence

Billing uses a private filesystem volume. No new database column, gateway route, external file fetch or storage service is needed. Set `BILLING_EVIDENCE_DIRECTORY` to an application-owned, persistent directory outside web roots. Mount the same volume for all Billing replicas that share the Billing database. Include the volume in the database backup and restore process, and limit write access to the Billing process. The development default is `./billing-evidence`.

## API

- `POST /api/meter-readings` with `application/json` remains available for readings without a file and for new HTTP(S) legacy links. Previously persisted links are returned unchanged. JSON cannot attach a managed image identifier.
- `POST /api/meter-readings` with `multipart/form-data` requires a JSON part named `reading` and a file part named `image`. Omit `reading.evidenceUrl` or send it as null. An authenticated OWNER or assigned STAFF saves the reading and its image in one request. On success, `201` returns a reading with `evidenceUrl` set to `/api/meter-readings/evidence/{uuid}`.
- `GET /api/meter-readings/evidence/{uuid}` serves the image to OWNER or STAFF assigned to the reading’s property. Billing resolves the exact managed URL to a persisted reading and verifies its room and property with Property on every STAFF download. Responses use a fixed image MIME type and `Cache-Control: no-store`. Missing or unlinked files return 404. Angular fetches managed bytes through its normal authenticated HTTP client.

The JDK image reader verifies and decodes JPEG or PNG before Billing re-encodes it. WEBP is unavailable with the bundled decoder. Client filenames and MIME labels are ignored. Empty images return 400, unsupported or undecodable contents return 415, and limits return 413. The default cap is 5 MiB, configured by `BILLING_EVIDENCE_MAX_SIZE`. If increasing it, also increase `BILLING_EVIDENCE_MAX_REQUEST_SIZE` (default 6 MiB) to allow multipart overhead. Before decoding, Billing caps each side at 6,000 pixels, total pixels at 12 million, and the estimated destination raster at 48 MiB. Billing applies the file limit to the stored image. Each instance processes one image at a time and returns retryable 503 `METER_EVIDENCE_BUSY` when saturated.

There is no staging endpoint. Billing validates the reading and creates its row in a transaction before writing its new UUID-named file. A write failure rolls back the row. A confirmed database rollback removes only the new file. A process crash or unknown commit outcome can leave an unlinked file, which cannot be read through the API. Operators can reconcile those files against managed URLs in Billing after the transaction outcome is known. Existing files are never overwritten or removed by this workflow.

Legacy HTTP(S) links are shown as explicit links in Angular. The application does not fetch them on the server or embed them inline.
