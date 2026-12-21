# Experimental Ninebot G30 encrypted telemetry port

This adapter runs only in the existing `NINEBOT_CRYPTO` branch after pairing.
The current connection flow does not automatically select that branch for
a G30. Unknown devices still follow the existing Xiaomi fallback. Model
detection, pairing and the BLE connection lifecycle are unchanged.

## What is new

- Read-only SHU inner `5A A5` frame builder / strict register-reply matching
  (different from the upstream plaintext P2 frame layout).
- Speed, fault and temperature reads target the ESC (`0x20`). Battery health
  (`0x3B`) targets the internal BMS (`0x22`). Replies must match the device,
  app address, register and requested byte count with command `0x01` or `0x04`.
- The cipher accepts a 7-byte inner command and requires at least 9 bytes
  on the wire. SHU validates the full frame length before decryption.
- Connection-scoped polling after the existing Ninebot handshake, with bounded
  timeouts, BLE fragmentation, epoch gating, and no write/lock commands.
- A late response for another register is skipped within the same timeout.
  The UI enters Ready only after a matching, parsed telemetry reply. Five
  consecutive failed reads retire the session.

## Validation status

**Experimental, no hardware verification.** Static protocol reasoning and JVM unit
tests cannot demonstrate that a Ninebot Max G30 accepts the authentication
sequence, that its firmware uses this frame layout, or that encrypted replies
are correctly authenticated. The upstream handshake remains unchanged.

Before enabling this by default in a release, verify the following on hardware.
1. Initial pairing, power-button prompt, reconnect, and wrong credentials.
2. A stationary speed read, battery data and unplugged/partial notifications.
3. Speed agreement with the dashboard and absence of phantom readings.
4. Bluetooth disconnect during a multi-chunk response and post-reconnect.
5. Non-G30 Xiaomi and non-Xiaomi models to avoid cross-protocol regressions.

The existing cipher implementation currently decodes ciphertext without a
verified per-frame authenticity check. Do not treat synthetic vectors as a
security guarantee. No write or lock controls are enabled by this change.

The frame layout and register requests are based on the
[`Bl0ck154/G30-Rokid-HUD` SHU port](https://github.com/Bl0ck154/G30-Rokid-HUD/pull/1).
The adapter uses this project's existing cipher and handshake.
