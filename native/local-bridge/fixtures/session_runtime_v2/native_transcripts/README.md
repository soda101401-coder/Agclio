# Native-shaped, synthetic lifecycle transcripts

These are hand-authored anonymous protocol-shaped fixtures, not real account or CLI recordings. No tool command is executed. The existing driver mocks and projectors consume the ordered inbound frames; there is no new replay framework.

- Codex: original echo, same-turn steer transport receipt, exact subsequent echo, blocking/nonblocking requests, late old-turn terminal, exact current terminal.
- OpenCode: native SSE text, two independently resolved requests (denial/rejection), enqueued/delivered inbox identity, reconnect cursor, authoritative failure followed by legacy idle.
- Admission receipts: distinguish a precise native turn/queue admission receipt from a generic write ACK or an unconfirmed/rejected submission. None of these are terminal execution receipts.

The fixture labels are test checkpoints, not invented provider events. These tests protect provider-native contracts; a driver-specific receipt may differ from another provider's. Mock/fixture tests do not substitute for live CLI or device acceptance.
