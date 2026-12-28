import { ConfirmModal, Focusable, showModal, useQuickAccessVisible } from "@decky/ui";
import { toaster } from "@decky/api";
import { ReactNode, createElement, useCallback, useEffect, useState } from "react";
import type { IconType } from "react-icons";
import {
  IoAdd, IoArrowBack, IoBluetooth, IoCameraOutline, IoCheckmark, IoCheckmarkCircle, IoChevronForward, IoDesktopOutline,
  IoDocumentOutline, IoEllipsisVertical, IoExpand, IoFolderOutline, IoGameControllerOutline, IoNotificationsOutline, IoPhonePortraitOutline, IoPowerOutline, IoRefresh, IoSwapHorizontal, IoTrashOutline, IoUnlink, IoWifi,
} from "react-icons/io5";
import {
  File, Kind, Off, Pairing, Peer, Place, Saved, State, Transfer, Use, Way, answerPairing, cancel, clear, failed, forget, getState, listFiles,
  pairWith, remove, search, send, setNotices, setOn, setUse, settle, startPairing, stopPairing,
} from "./api";
import { errorText, formatBytes, formatDate, strings } from "./i18n";
import { Full, Preview, isPicture } from "./preview";
import { CSS, GREEN, RED } from "./styles";

const POLL_MS = 700;
const PLACES: Place[] = ["shots", "downloads", "pictures", "documents"];
const KIND_ICONS: Record<Kind, IconType> = {
  deck: IoGameControllerOutline, android: IoPhonePortraitOutline, pc: IoDesktopOutline,
};
const USES: [Use, IconType][] = [["auto", IoSwapHorizontal], ["wifi", IoWifi], ["bluetooth", IoBluetooth]];
const keyOf = (file: File) => `${file.place}:${file.id}`;
const cx = (...names: (string | false | undefined)[]) => names.filter(Boolean).join(" ");

const SHOWN = 60;
/** Every received file on its own, with the transfer it came in. */
const arrived = (recent: State["recent"]) => recent.flatMap(item => item.names.map(name => ({
  item, key: `${item.id}:${name}`, file: { place: "downloads", id: name, name, size: 0, modified: item.time } as File,
}))).slice(0, SHOWN);

// Kept while the panel is closed: Steam unmounts it every time.
const kept: { tab: number; chosen: File[] | null; place: Place | null; last: File[] } = { tab: 0, chosen: null, place: null, last: [] };

export const act = async (work: Promise<object>) => {
  const result = await settle(work);
  if (failed(result)) toaster.toast({ title: "Hop", body: errorText(result.error) });
  return !failed(result);
};

function Press({ className, label, onPress, children, onOptions, options }: {
  className: string; label: string; onPress: () => void; children: ReactNode; onOptions?: () => void; options?: string;
}) {
  const [pressed, setPressed] = useState(0);
  useEffect(() => {
    if (!pressed) return;
    const timer = setTimeout(() => setPressed(0), 300);
    return () => clearTimeout(timer);
  }, [pressed]);
  return <Focusable noFocusRing focusClassName="hp-focus" role="button" aria-label={label} onOKActionDescription={label}
    onOptionsButton={onOptions} onOptionsActionDescription={options} className={cx(className, pressed > 0 && "hp-pressed")}
    onActivate={() => { setPressed(count => count + 1); onPress(); }}>{children}</Focusable>;
}

const Go = ({ text, icon: Icon, main, onPress }: { text: string; icon?: IconType; main?: boolean; onPress: () => void }) =>
  <Press className={cx("hp-btn", main && "hp-go")} label={text} onPress={onPress}>{Icon && <Icon size={17} />}{text}</Press>;

const Card = ({ icon: Icon, file, title, sub, on, end, ...rest }: {
  icon: IconType; file?: File; title: string; sub: ReactNode; on?: boolean; end?: ReactNode; label: string; onPress: () => void;
  onOptions?: () => void; options?: string;
}) => <Press className={cx("hp-card", on && "hp-on")} {...rest}>
  {file ? <Preview key={keyOf(file)} file={file}><Icon size={18} /></Preview> : <div className="hp-icon"><Icon size={18} /></div>}
  <div className="hp-main"><div className="hp-cut">{title}</div><div className="hp-dim hp-cut">{sub}</div></div>
  {end}
</Press>;

/** A picture's card, with its button to see it larger beside it. */
const Row = ({ file, onView, children }: { file: File; onView: (file: File) => void; children: ReactNode }) => isPicture(file.name)
  ? <Focusable className="hp-row" flow-children="row">{children}
    <Press className="hp-card hp-side" label={strings().enlarge} onPress={() => onView(file)}><IoExpand size={18} /></Press></Focusable>
  : <>{children}</>;

/** WiFi or Bluetooth: green the one in use, or the one that would be used now; grey the other; red when it cannot be used. */
type Look = "on" | "idle" | "off";
const lookOf = (peer: Saved, way: Way): Look => peer.off.includes(way) ? "off" : way === peer.way ? "on" : "idle";
const TINTS: Record<Look, string> = { on: GREEN, idle: "rgba(235, 235, 245, .4)", off: RED };
const Route = ({ way, look = "on" }: { way?: Way; look?: Look }) => way ? <span className={cx("hp-pill", look !== "on" && `hp-${look}`)}>
  {way === "bluetooth" ? <IoBluetooth size={13} /> : <IoWifi size={13} />}{way === "bluetooth" ? "Bluetooth" : "WiFi"}</span> : null;

const WayIcon = ({ way, look = "on" }: { way: Way; look?: Look }) => way ? createElement(way === "bluetooth" ? IoBluetooth : IoWifi,
  { size: 17, color: TINTS[look] }) : null;

/** The same tabs as CoreSense: the light part slides under the chosen one. */
const Tabs = ({ items, value, onChange }: { items: string[]; value: number; onChange: (index: number) => void }) =>
  <Focusable className="hp-tabs" flow-children="row">
    <div className="hp-thumb" style={{ width: `calc((100% - 4px) / ${items.length})`, transform: `translateX(${value * 100}%)` }} />
    {items.map((item, index) => <Press key={item} className={cx("hp-tab", index === value && "hp-chosen")} label={item} onPress={() => onChange(index)}>{item}</Press>)}
  </Focusable>;

const Tick = () => <IoCheckmarkCircle size={20} color={GREEN} />;

function Job({ job, onSeen }: { job: Transfer; onSeen?: () => void }) {
  const t = strings();
  const sending = !!onSeen;
  const over = ["done", "failed", "cancelled"].includes(job.state);
  if (over) return <div className="hp-job">
    <div className="hp-title hp-cut">{job.state === "done" ? t.sent(job.name)
      : job.state === "cancelled" ? t.cancelled : t.notSent(job.name)}</div>
    {job.state === "failed" && <div className="hp-dim">{errorText(job.error)}</div>}
    <Go text={t.ok} icon={job.state === "done" ? IoCheckmark : undefined} main onPress={() => onSeen?.()} />
  </div>;
  const blue = job.route === "bluetooth";
  return <div className="hp-job">
    <div className="hp-title hp-cut">{sending ? t.sending(job.name) : t.receiving(job.name)}</div>
    <div className="hp-dim hp-cut">{job.current}</div>
    {job.route && <div style={{ marginTop: 10 }}><Route way={job.route} /></div>}
    <div className="hp-track"><i style={{ transform: `scaleX(${job.total ? Math.min(1, job.done / job.total) : 0})` }} /></div>
    <div className="hp-dim">{job.state === "connecting" ? t.connecting
      : t.of(formatBytes(job.done), formatBytes(job.total))}</div>
    {sending && blue && <div className="hp-note">{t.overBluetooth}</div>}
    {job.state === "waiting" && <div className="hp-note">{t.waiting}</div>}
    <Go text={t.cancel} onPress={() => void act(cancel(job.id))} />
  </div>;
}

function Link({ pairing, address, phone }: { pairing: NonNullable<Pairing>; address: string | null; phone: boolean }) {
  const t = strings();
  const [busy, setBusy] = useState(false);
  const again = async () => { setBusy(true); await act(search()); setBusy(false); };
  switch (pairing.stage) {
    case "search": return <>
      <div className="hp-title">{t.linkTitle}</div>
      <div className="hp-dim">{t.linkHint}</div>
      {phone && <div className="hp-note">{t.bondSaved}</div>}
      {pairing.found.map(peer => <Card key={peer.id} icon={KIND_ICONS[peer.kind]} title={peer.name} sub={peer.address}
        label={t.linkWith(peer.name)} onPress={() => void act(pairWith(peer.address, peer.port))} />)}
      {address && <div className="hp-note">{t.address(address)}</div>}
      <Go text={busy ? "…" : t.again} icon={IoRefresh} main onPress={() => { if (!busy) void again(); }} />
      <Go text={t.back} onPress={() => void act(stopPairing())} />
    </>;
    case "bluetooth":
    case "code": return <>
      <div className="hp-title hp-cut">{pairing.stage === "code" ? t.linkWith(pairing.name) : t.bond}</div>
      <div className="hp-code">{pairing.code.slice(0, 3)} {pairing.code.slice(3)}</div>
      <div className="hp-dim" style={{ textAlign: "center" }}>{t.sameNumber}</div>
      <Go text={t.yes} icon={IoCheckmark} main onPress={() => void act(answerPairing(true))} />
      <Go text={t.no} onPress={() => void act(answerPairing(false))} />
    </>;
    case "wait": return <>
      <div className="hp-title">{t.linkTitle}</div><div className="hp-dim">{pairing.closed ? t.openIt : t.wait}</div>
      <Go text={t.cancel} onPress={() => void act(stopPairing())} />
    </>;
    default: return <>
      <div className="hp-title">{pairing.stage === "done" ? t.linked(pairing.name) : t.notLinked}</div>
      {pairing.stage === "done" && <div className="hp-note">{t.bondHint}</div>}
      {pairing.stage === "failed" && <div className="hp-dim">{errorText(pairing.error)}</div>}
      <Go text={t.ok} main onPress={() => void act(stopPairing())} />
    </>;
  }
}

export function Panel() {
  const t = strings();
  const visible = useQuickAccessVisible();
  const [state, setState] = useState<State | Off | null>(null);
  const [tab, setTabState] = useState(kept.tab);
  const [chosen, setChosenState] = useState(kept.chosen);
  const [place, setPlaceState] = useState(kept.place);
  const [files, setFiles] = useState<File[] | null>(null);
  const [view, setView] = useState<File | null>(null);
  const [open, setOpen] = useState<string | null>(null);
  const [device, setDevice] = useState<string | null>(null);
  const [shot, setShot] = useState<File | null>(null);
  const setChosen = (value: File[] | null) => { kept.chosen = value; setChosenState(value); };
  const setTab = (value: number) => { kept.tab = value; setTabState(value); };
  const setPlace = (value: Place | null) => { kept.place = value; setFiles(null); setPlaceState(value); };

  const refresh = useCallback(async () => {
    const result = await settle(getState());
    if (!failed(result)) setState(result);
  }, []);
  useEffect(() => {
    if (!visible) return;
    void refresh();
    const timer = setInterval(refresh, POLL_MS);
    return () => clearInterval(timer);
  }, [visible]);
  useEffect(() => {
    if (!visible) return;
    let alive = true;
    void settle(listFiles(place ?? "shots")).then(result => {
      if (!alive || failed(result)) return;
      if (place) setFiles(result.files); else setShot(result.files[0] ?? null);
    });
    return () => { alive = false; };
  }, [visible, place]);

  if (!state) return <div className="hp"><style>{CSS}</style></div>;
  const run = (work: Promise<object>) => void act(work).then(refresh);
  if (!state.on) return <div className="hp"><style>{CSS}</style><Focusable>
    <div className="hp-title">{t.offTitle}</div><div className="hp-note">{t.offBody}</div>
    <Go text={t.powerOn} icon={IoPowerOutline} main onPress={() => run(setOn(true))} />
  </Focusable></div>;
  // Until something else is chosen, the latest screenshot is what will be sent; its card shows it.
  const picked = chosen ?? (shot ? [shot] : []);
  const has = (file: File) => picked.some(item => keyOf(item) === keyOf(file));
  const toggle = (file: File) => {
    const base = chosen ?? (place ? [] : picked);
    setChosen(base.some(item => keyOf(item) === keyOf(file)) ? base.filter(item => keyOf(item) !== keyOf(file)) : [...base, file]);
  };
  const sendTo = async (peer: Peer) => {
    if (!picked.length) return void toaster.toast({ title: "Hop", body: t.choose });
    if (await act(send(peer.id, picked.map(({ place, id }) => ({ place, id }))))) { kept.last = picked; setChosen(null); }
    void refresh();
  };
  const seen = () => {
    // What was not sent stays chosen, to try again.
    if (state.sending?.state !== "done" && kept.last.length && !chosen?.length) setChosen(kept.last);
    run(clear());
  };
  const unlink = (peer: Peer) => showModal(<ConfirmModal strTitle={t.unlinkTitle(peer.name)} strDescription={t.unlinkBody}
    strOKButtonText={t.unlink} strCancelButtonText={t.cancel} onOK={() => { setDevice(null); run(forget(peer.id)); }} />);

  const erase = (transfer: string, name: string) => showModal(<ConfirmModal strTitle={t.removeTitle(name)} strDescription={t.removeBody}
    strOKButtonText={t.remove} strCancelButtonText={t.cancel} onOK={() => { setOpen(null); run(remove(transfer, name)); }} />);

  const turnOff = () => {
    const off = () => run(setOn(false));
    if (!state.receiving.length && !["connecting", "running"].includes(state.sending?.state ?? "")) return off();
    showModal(<ConfirmModal strTitle={t.turnOffTitle} strDescription={t.turnOffBody} strOKButtonText={t.powerOff} strCancelButtonText={t.cancel} onOK={off} />);
  };

  const link = <Go text={state.peers.length ? t.link : t.linkTitle} icon={IoAdd} main={!state.peers.length} onPress={() => run(startPairing())} />;
  const toSend = () => place ? <>
    <div className="hp-title">{t.places[place]}</div>
    <div className="hp-dim">{t.selected(chosen?.length ?? 0)}</div>
    <Go text={t.back} main onPress={() => setPlace(null)} />
    {files?.length === 0 && <div className="hp-note">{t.nothingHere}</div>}
    {files?.map(file => {
      const on = !!chosen && has(file);
      return <Row key={keyOf(file)} file={file} onView={setView}><Card icon={place === "shots" ? IoCameraOutline : IoDocumentOutline} file={file}
        title={file.name} sub={`${formatBytes(file.size)} · ${formatDate(file.modified)}`} label={t.select} on={on} end={on && <Tick />}
        onPress={() => toggle(file)} /></Row>;
    })}
  </> : !state.peers.length ? <><div className="hp-note">{t.noDevices}</div>{link}</> : <>
    <div className="hp-title">{t.choose}</div>
    <div className="hp-dim">{t.selected(picked.length)}</div>
    {shot && <Row file={shot} onView={setView}><Card icon={IoCameraOutline} file={shot} title={t.lastShot} sub={formatDate(shot.modified)} label={t.select}
      on={has(shot)} end={has(shot) && <Tick />} onPress={() => toggle(shot)} /></Row>}
    {PLACES.map(key => <Card key={key} icon={key === "shots" ? IoCameraOutline : IoFolderOutline} title={t.places[key]}
      sub={t.selected(picked.filter(file => file.place === key).length)} label={t.places[key]}
      end={<IoChevronForward size={16} />} onPress={() => setPlace(key)} />)}
    <div className="hp-caption">{t.sendTo}</div>
    {state.peers.map(peer => <Card key={peer.id} icon={KIND_ICONS[peer.kind]} title={peer.name} sub={t.pressToSend}
      end={<div className="hp-ways">{peer.ways.map(way => <WayIcon key={way} way={way} look={lookOf(peer, way)} />)}</div>} label={t.sendTo} onPress={() => void sendTo(peer)} />)}
  </>;
  const devices = () => <>
    {!state.peers.length && <div className="hp-note">{t.noDevices}</div>}
    {state.peers.map(peer => <div key={peer.id} className="hp-row">
      <div className="hp-card">
        <div className="hp-icon">{createElement(KIND_ICONS[peer.kind], { size: 18 })}</div>
        <div className="hp-main"><div className="hp-cut">{peer.name}</div>{peer.ways.length ? <div className="hp-ways">{peer.ways.map(way => <Route key={way} way={way} look={lookOf(peer, way)} />)}</div> : <div className="hp-dim">{t.savedOne}</div>}</div>
      </div>
      <Press className="hp-card hp-side" label={t.options} onPress={() => setDevice(peer.id)}><IoEllipsisVertical size={18} /></Press>
    </div>)}
    {link}
    <Card icon={IoNotificationsOutline} title={t.notices} sub={t.noticesHint} label={state.notices ? t.turnOff : t.turnOn}
      end={<div className={cx("hp-switch", state.notices && "hp-yes")}><i /></div>} onPress={() => run(setNotices(!state.notices))} />
    <Card icon={IoPowerOutline} title={t.hop} sub={<div style={{ whiteSpace: "normal" }}>{t.hopHint}</div>} label={t.powerOff} end={<div className="hp-switch hp-yes"><i /></div>} onPress={turnOff} />
    {state.wifi_error && <div className="hp-note">{t.noWifi}</div>}
    {!state.bluetooth.ready && state.bluetooth.error !== "starting" && <div className="hp-note">{t.noBluetooth}</div>}
  </>;
  const about = state.peers.find(peer => peer.id === device);
  const settings = (peer: Saved) => <Focusable onCancelButton={() => setDevice(null)}>
    <div className="hp-top"><Press className="hp-btn hp-go" label={t.back} onPress={() => setDevice(null)}><IoArrowBack size={18} /></Press>
      <div className="hp-title hp-cut">{peer.name}</div></div>
    <div className="hp-caption">{t.sendBy}</div>
    {USES.map(([use, icon]) => <Card key={use} icon={icon} title={t.uses[use]} sub={t.usesHint[use]} label={t.select} on={peer.use === use}
      end={peer.use === use && <Tick />} onPress={() => run(setUse(peer.id, use))} />)}
    <div className="hp-note">{peer.told ? t.usedByBoth : t.notTold(peer.name)}</div>
    {!peer.bonded && <div className="hp-note">{t.notBonded}</div>}
    <Go text={t.unlink} icon={IoUnlink} onPress={() => unlink(peer)} />
  </Focusable>;
  const received = () => state.recent.length === 0 ? <div className="hp-note">{t.noneReceived}</div> : <>
    <div className="hp-caption">{t.inDownloads}</div>
    {arrived(state.recent).map(({ item, key, file }) => <div key={key}>
      <Row file={file} onView={setView}><Card icon={IoDocumentOutline} file={file} title={file.name}
        sub={<><div className="hp-cut">{t.from(item.from, 1)}</div><div className="hp-cut">{formatDate(item.time)}</div></>}
        label={t.options} on={open === key} end={<WayIcon way={item.way} />} onPress={() => setOpen(open === key ? null : key)} /></Row>
      {open === key && <Go text={t.remove} icon={IoTrashOutline} onPress={() => erase(item.id, file.name)} />}
    </div>)}
  </>;

  const page = state.pairing ? <Link pairing={state.pairing} address={state.address} phone={state.peers.some(peer => peer.kind === "android")} /> : view ? <Focusable onCancelButton={() => setView(null)}>
    <div className="hp-top"><Press className="hp-btn hp-go" label={t.back} onPress={() => setView(null)}><IoArrowBack size={18} /></Press>
      <div className="hp-title hp-cut">{view.name}</div></div>
    <Full key={keyOf(view)} file={view} none={t.noPicture} />
  </Focusable> : about ? settings(about) : <>
    <Tabs items={t.tabs} value={tab} onChange={setTab} />
    {state.sending && <Job job={state.sending} onSeen={seen} />}
    {state.receiving.map(job => <Job key={job.id} job={job} />)}
    {[toSend, received, devices][tab]()}
  </>;
  return <div className="hp"><style>{CSS}</style><Focusable>{page}</Focusable></div>;
}
