// What the window asks of the service. See src-tauri/src/main.rs.
import { invoke } from "@tauri-apps/api/core";

export type Way = "wifi" | "bluetooth";
export type Use = "auto" | Way;

/** `use`: the only way that the two use, chosen on either of them; `told`: the other one knows it. `way` is the one that a
 * transfer would take now, `off` those that cannot be used. */
export type Peer = { id: string; name: string; kind: string; use: Use; told: boolean; bonded: boolean; ways: Way[]; way: Way | null; off: Way[] };
export type Transfer = {
  id: string; state: "connecting" | "running" | "waiting" | "done" | "cancelled" | "failed"; name: string; route: Way | null; total: number; done: number;
  items: number; finished: number; current: string; error: string | null; names: string[];
};
export type Received = { id: string; from: string; names: string[]; way: Way | null; time: number };
export type Near = { id: string; name: string; kind: string; address: string | null; bluetooth: string | null };
export type Linking =
  | { stage: "search"; found: Near[]; looking: boolean } | { stage: "wait"; closed: boolean } | { stage: "code"; code: string; name: string; kind: string }
  | { stage: "bluetooth"; code: string } | { stage: "done"; name: string; kind: string } | { stage: "failed"; error: string };
/** Turned off, Hop says nothing else. */
export type Off = { on: false };
export type State = {
  on: true;
  name: string; address: string | null; wifi_error: string | null; bluetooth: { ready: boolean; on: boolean };
  peers: Peer[]; sending: Transfer | null; receiving: Transfer[]; recent: Received[]; linking: Linking | null;
};
/** What the Linux installer found (install.rs); `installed` is the version there. */
export type Setup = { remove: boolean; version: string; installed: string | null; offer: "new" | "update" | "changes" | "same" | "older" | null };
export type Chosen = { path: string; name: string; size: number };

export const api = {
  state: () => invoke<State | Off>("state"),
  describe: (paths: string[]) => invoke<Chosen[]>("describe", { paths }),
  picture: (path: string) => invoke<ArrayBuffer>("picture", { path }),
  receivedPicture: (id: string, name: string) => invoke<ArrayBuffer>("received_picture", { id, name }),
  send: (peer: string, paths: string[]) => invoke<void>("send", { peer, paths }),
  cancel: (id: string) => invoke<void>("cancel", { id }),
  clear: () => invoke<void>("clear"),
  open: (id: string, name: string, folder: boolean) => invoke<void>("open_received", { id, name, folder }),
  remove: (id: string, name: string) => invoke<void>("delete_received", { id, name }),
  startLinking: () => invoke<void>("start_linking"),
  search: () => invoke<void>("search"),
  pick: (id: string) => invoke<void>("pick", { id }),
  pairWith: (address: string) => invoke<void>("pair_with", { address }),
  answer: (accepted: boolean) => invoke<void>("answer_linking", { accepted }),
  stopLinking: () => invoke<void>("stop_linking"),
  prepare: (peer: string) => invoke<void>("prepare", { peer }),
  choose: (peer: string, way: Use) => invoke<void>("choose", { peer, way }),
  forget: (peer: string) => invoke<void>("forget", { peer }),
  notices: (on?: boolean) => invoke<boolean>("notices", { on }),
  turn: (on: boolean) => invoke<void>("turn", { on }),
  autostart: (on?: boolean) => invoke<boolean>("autostart", { on }),
  install: () => invoke<void>("install"),
  uninstall: () => invoke<void>("uninstall"),
  finish: () => invoke<void>("finish"),
  quit: () => invoke<void>("quit"),
};
