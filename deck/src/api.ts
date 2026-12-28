import { callable } from "@decky/api";

export type Kind = "deck" | "android" | "pc";
export type Place = "shots" | "downloads" | "pictures" | "documents";
export type File = { place: Place; id: string; name: string; size: number; modified: number };
export type Way = "wifi" | "bluetooth" | null;
export type Peer = { id: string; name: string; kind: Kind; last?: Way };
export type Use = "auto" | "wifi" | "bluetooth";
/** `use`: the only way that the two use, chosen on either of them; `told`: the other one knows it. `bonded`: the two systems are paired, which Bluetooth needs.
    `ways`: the ones that are ready to use with it. `way`: the one a transfer would take now. `off`: those that
    cannot be used, turned off on either side or without an answer. */
export type Saved = Peer & { use: Use; told: boolean; bonded: boolean; ways: Way[]; way: Way; off: Way[] };
export type Found = Peer & { address: string; port: number };
export type Transfer = {
  id: string; peer: string; name: string; state: "connecting" | "running" | "waiting" | "done" | "cancelled" | "failed";
  route?: Way; total: number; done: number; items: number; finished: number; current: string;
  error: string | null;
};
export type Pairing = null
  | { stage: "search"; found: Found[] } | { stage: "wait"; closed: boolean } | { stage: "code"; code: string; name: string; kind: Kind }
  | { stage: "bluetooth"; code: string } | { stage: "done"; name: string } | { stage: "failed"; error: string };
/** Turned off, Hop says nothing else. */
export type Off = { on: false };
export type State = {
  on: true;
  name: string; address: string | null; wifi_error: string | null; bluetooth: { ready: boolean; error: string | null };
  peers: Saved[]; sending: Transfer | null; receiving: Transfer[]; recent: { id: string; from: string; names: string[]; way: Way; time: number }[];
  pairing: Pairing; notices: boolean;
};
type Failure = { error: string };
type Done = { ok: true } | Failure;

export const getState = callable<[], State | Off | Failure>("get_state");
export const listFiles = callable<[Place], { files: File[] } | Failure>("list_files");
export const preview = callable<[Place, string, boolean], { image: string | null } | Failure>("preview");
export const remove = callable<[string, string], Done>("delete");
export const send = callable<[string, { place: Place; id: string }[]], Done>("send");
export const cancel = callable<[string], Done>("cancel");
export const clear = callable<[], Done>("clear");
export const startPairing = callable<[], Done>("start_pairing");
export const search = callable<[], Done>("search");
export const pairWith = callable<[string, number], Done>("pair_with");
export const answerPairing = callable<[boolean], Done>("answer_pairing");
export const stopPairing = callable<[], Done>("stop_pairing");
export const setUse = callable<[string, Use], Done>("use");
export const setNotices = callable<[boolean], Done>("set_notices");
export const setOn = callable<[boolean], Done>("set_on");
export const forget = callable<[string], Done>("forget");

/** A rejected call (backend restarted) is shown like a backend error. */
export const settle = <T,>(work: Promise<T>): Promise<T | Failure> => work.catch(() => ({ error: "io" }));
export const failed = (value: object | null): value is Failure =>
  !!value && "error" in value && typeof value.error === "string" && !("state" in value);
