# Hop protocol, version 1

One protocol for the Deck, Android and the PC. It needs only a reliable stream of bytes, so it is the same over
WiFi (TCP) and over Bluetooth (RFCOMM). Every device can send and receive. A transfer is always between two.

## Identity and encryption

- Each device makes one self-signed P-256 certificate. Its id is the SHA-256 of the certificate (DER, hex).
- Every connection is TLS 1.3, over Bluetooth too. No session tickets.
- Paired devices present their certificate on both sides and accept only the exact one saved when pairing.
  Names, addresses and dates in it are ignored.
- A connection with no client certificate can only pair, and only while the other device shows its pairing screen.

## Messages

A message is a 4-byte big-endian length and that many bytes of UTF-8 JSON (at most 1 MiB) with a `type`.

## Pairing (once for each two devices)

`A` connects without a certificate; it reads the certificate of `B` from TLS.

1. A -> B `pair`: `protocol`, `name`, `kind` (`deck`, `android`, `pc`), `cert` (PEM), `commit` = SHA-256(nonceA + derA),
   and `bluetooth` (its address) when it knows it
2. B -> A `pair`: `name`, `kind`, `nonce` (32 random bytes, hex) and `bluetooth`
3. A -> B `reveal`: `nonce`. B checks the commit.
4. Both show code = SHA-256("hop-pair-1" + derA + derB + nonceA + nonceB) as a big-endian number, mod 1 000 000, 6 digits.
5. The person checks that both screens show the same code. Each side sends `confirm` with `ok`. Saved only if both are true.

`B` answers `reject` to 1 while its pairing screen is closed. `A` then asks the person to open it and tries again every
1.5 s, for three minutes. While the code is on the screen, a `confirm` that is false or a connection that closes takes it away
at once: otherwise the old code would stay there and turn away the next attempt.

The commit keeps somebody in the middle from searching for keys that give the same code.

## Transfer

1. `offer`: `protocol`, `id` (32 hex digits), `files`: [{`name`, `size`}]
2. `accept`: `index` and `offset` of the first byte that is missing. Or `reject` with `reason`.
3. For each file from `index`: chunks (4-byte length and data, at most 1 MiB), a length of 0 at the end, and a message
   `end` with `sha256` of the whole file. A length of 0xFFFFFFFF means that the sender cancelled.
4. `saved` with the final `name`, or `error` with `code`, for each file.

If the connection is lost, the sender connects again, over WiFi or Bluetooth, and offers the same `id`. The receiver
drops the old connection and answers with the point where it was, so nothing is sent twice.

The receiver does not close first: after its last message it waits up to 3 s for the sender to close, because closing
Bluetooth can throw away what is still on its way.

Pairing works over Bluetooth too, for networks that keep their devices apart. Only while its pairing screen is open, the
Deck or the PC sends a Bluetooth low energy advertisement, so the phone and the PC list only devices with Hop. It has manufacturer
data with company 0xFFFF: `HOP1` in ASCII, the kind (1 deck, 2 pc), the first 8 bytes of its id, and its Bluetooth
address (6 bytes, zeros when unknown: then it is the one that sends). It is sent every 100 to 150 ms. WiFi is tried first when there are both. Over Bluetooth the systems are paired before (see "Bluetooth"), so
the person compares two numbers: the one of the systems and Hop's.

A connection that ends before the six digits are shown changes nothing: the pairing screen goes on waiting. Only one
code is on the screen at a time.

## Finding a device

There is no "connected" state to go stale. When the person sends something, all of these are tried:

- the last addresses that worked, and the gateway of the network (the phone, when it is the hotspot);
- a UDP broadcast on port 47321: `{"hop": 1, "ask": true}`; answer `{"hop": 1, "id", "name", "kind", "port",
  "bluetooth"}`, the last one false when its Bluetooth is off;
- Bluetooth, when WiFi gives no answer.

While its screen is open, an app sends the same question every five seconds, also straight to the last addresses, to show
which way a transfer would take. It sends it up to three times in two seconds, because WiFi loses packets. The one that
goes straight to an address also has the `id` and `bluetooth` of the one that asks, and counts as much as an answer: WiFi goes
from there to here, so both sides see the same. The broadcast does not have them: some routers pass broadcasts between their
2.4 and 5 GHz bands and, at times, nothing else.

WiFi is taken as lost after 15 s without hearing from a device, or at once without a network. From 10 s on, only Bluetooth
can tell whether it is on there: it is greeted (see "Bluetooth"), at most every 11 s, and after two failures in a row it is
taken as off until it answers. Not more often: many devices have one antenna for both, and Bluetooth then makes WiFi worse.

## The way that the two use

Each two devices share one choice: `auto`, `wifi` or `bluetooth`, the only way in which either of them sends to the other.
It can be changed on both. What is received is taken over any way, so while they do not agree nothing is lost.

- Each side keeps `use` and `change`, a number that starts at 0 with `auto` and goes up by one each time the person changes it there.
- The one that changed it connects, over whichever way answers, and sends `use`: `use`, `change`. It is only taken from a
  paired device over TLS.
- The other one keeps the pair with the highest `change`; if they are equal and `use` is not, the one of the device with the
  lowest id. It answers `use` with what holds, and the first one does the same with the answer.
- Without an answer it is tried again every 15 s while the screen is open.

Answers are only hints: TLS proves who it is. TCP uses port 47321 too.

## Bluetooth

Classic Bluetooth, RFCOMM, with the same TLS and messages on top. TLS is what protects it,
but Android turns down a connection without Bluetooth's own encryption, so the two systems must be paired once too. Hop
asks for it: the phone opens a secure RFCOMM connection, which makes Android start the pairing, and the Deck answers with
an agent of its own while its pairing screen is open. Both show a number, and the person compares it.

Meanwhile the Deck is also visible (discoverable): otherwise BlueZ turns away every device its system is not paired with
(HCI error 0x0F) before there is a number to show. After three minutes, or when the screen closes, it is hidden again;
searching again starts it over. Once paired, being visible is not needed.

After that, each time the app starts, the phone connects over Bluetooth once, with TLS, and closes without a message. The Deck keeps the address it
came from, so both can show that Bluetooth is ready to use with that device; it does not mean that it answers now. That is what more greetings are for, from either side, when WiFi does not reach it.

- The Deck and the PC listen on RFCOMM channel 27, with no service record.
- Android cannot choose its channel: it publishes the service `7b0f5b2e-64c1-4d0e-9a3b-0d5e6c1f4a27`, and the others
  look up the channel (SDP).
- Android does not know its own address. The others try the address that worked before, then each device paired in the
  system that has the service. TLS proves which one is right.
