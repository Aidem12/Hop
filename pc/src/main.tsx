import { getCurrentWebview } from "@tauri-apps/api/webview";
import { open as pick } from "@tauri-apps/plugin-dialog";
import { render } from "preact";
import { useEffect, useRef, useState } from "preact/hooks";
import { api, type Chosen, type Linking, type Off, type Peer, type Received, type State, type Transfer, type Use, type Way } from "./api";
import { errorText, formatBytes, formatDate, linux, t } from "./i18n";
import { Icon, kindIcon, type IconName } from "./icons";
import { Ask, isPicture, Thumb, Viewer, type Load } from "./pictures";

const FEW = 4;                 // files that are shown before "See all"
type View = { name: string; load: Load };

/** Green: what a transfer would take now. Red: it cannot be used. Grey: ready, or not known yet. */
const Ways = ({ peer }: { peer: Peer }) => <span className="ways">{peer.ways.map(way => {
  const how = peer.way === way ? "now" : peer.off.includes(way) ? "off" : "idle";
  const text = how === "now" ? t.wayNow[way] : how === "off" ? t.wayOff[way] : t.wayIdle[way];
  return <span key={way} className={`way ${how}`} title={text} role="img" aria-label={text}><Icon name={way} /></span>;
})}</span>;

const Go = ({ icon, text, main, act, off }: { icon?: IconName; text: string; main?: boolean; act: () => void; off?: boolean }) =>
  <button className={`go ${main ? "" : "no"}`} disabled={off} onClick={act}>{icon && <Icon name={icon} />}{text}</button>;

const Pill = ({ way }: { way: Way }) => <span className={`pill ${way}`}><Icon name={way} size={14} />{way === "wifi" ? "WiFi" : "Bluetooth"}</span>;

function Progress({ job, sent }: { job: Transfer; sent: boolean }) {
  const over = ["done", "failed", "cancelled"].includes(job.state);
  // It began over WiFi and goes on over Bluetooth.
  const first = useRef<Way | null>(null);
  if (job.state === "running") first.current ??= job.route;
  const changed = !over && sent && first.current === "wifi" && job.route === "bluetooth";
  const title = !over ? (sent ? t.sending : t.receiving)(job.name) : job.state === "done" ? t.sent(job.name) : job.state === "cancelled" ? t.cancelled : t.notSent(job.name);
  const note = job.state === "failed" ? errorText(job.error) : job.state === "waiting" ? t.waiting : changed ? t.overBluetooth : null;
  return <section className={`card progress ${job.state}`} aria-live="polite">
    <div className="row"><b className="cut grow">{title}</b>{job.route && !(over && job.state !== "done") && <Pill way={job.route} />}</div>
    <div className="sub cut">{over && job.items > 1 ? t.chosen(job.items, formatBytes(job.total)) : job.current}</div>
    {!over && <div className="track"><i style={{ width: `${job.total ? job.done / job.total * 100 : 0}%` }} /></div>}
    {!over && <div className="sub">{job.state === "connecting" && !job.done ? t.connecting : t.of(formatBytes(job.done), formatBytes(job.total))}</div>}
    {note && <p className="note">{note}</p>}
    {over ? <Go icon="check" text={t.ok} act={() => void api.clear()} /> : <Go text={t.cancel} act={() => void api.cancel(job.id)} />}
  </section>;
}

function Files({ files, change, view }: { files: Chosen[]; change: (files: Chosen[]) => void; view: (view: View) => void }) {
  const [all, setAll] = useState(false);
  const total = files.reduce((sum, file) => sum + file.size, 0);
  return <section className="card list">
    <div className="row"><span className="sub grow">{t.chosen(files.length, formatBytes(total))}</span><button className="text" onClick={() => change([])}>{t.clearAll}</button></div>
    {(all ? files : files.slice(0, FEW)).map(file => <div className="row file" key={file.path}>
      <Thumb id={file.path} name={file.name} load={() => api.picture(file.path)} />
      <span className="grow"><span className="cut">{file.name}</span><span className="sub cut">{formatBytes(file.size)}</span></span>
      {isPicture(file.name) && <button className="round" aria-label={t.enlarge(file.name)} onClick={() => view({ name: file.name, load: () => api.picture(file.path) })}><Icon name="expand" /></button>}
      <button className="round" aria-label={t.removeOne(file.name)} onClick={() => change(files.filter(other => other !== file))}><Icon name="close" /></button>
    </div>)}
    {files.length > FEW && <button className="text wide" onClick={() => setAll(!all)}>{all ? t.seeLess : t.seeAll(files.length)}</button>}
  </section>;
}

function SendTab({ state, files, add, change, view, link, options }: {
  state: State; files: Chosen[]; add: (paths: string[]) => void; change: (files: Chosen[]) => void; view: (view: View) => void; link: () => void; options: (id: string) => void;
}) {
  const [target, setTarget] = useState(localStorage.target ?? "");
  const [error, setError] = useState<string | null>(null);
  const peer = state.peers.find(one => one.id === target) ?? (state.peers.length === 1 ? state.peers[0] : undefined);
  const busy = !!state.sending && ["connecting", "running"].includes(state.sending.state);
  const choose = async () => {
    const paths = await pick({ multiple: true });
    if (paths) add(paths);
  };
  const send = () => peer && api.send(peer.id, files.map(file => file.path)).then(() => { setError(null); change([]); }, code => setError(errorText(code)));
  return <>
    <button className={`drop ${files.length ? "small" : ""}`} onClick={() => void choose()}>
      <Icon name={files.length ? "add" : "upload"} size={files.length ? 20 : 30} />{files.length ? t.addMore : <><span>{t.drop}</span><span className="sub">{t.dropHint}</span></>}
    </button>
    {files.length > 0 && <Files files={files} change={change} view={view} />}
    <h2>{t.sendTo}</h2>
    {state.peers.length === 0 && <><p className="sub">{t.noDevices}</p><Go icon="add" text={t.link} main act={link} /></>}
    {state.peers.map(one => <Device key={one.id} peer={one} chosen={one === peer} sub={one === peer ? t.isChosen : t.choose} act={() => { localStorage.target = one.id; setTarget(one.id); }} options={options} />)}
    {error && <p className="note bad" role="alert">{error}</p>}
    {state.peers.length > 0 && <div className="foot"><Go main icon="send" off={!files.length || !peer || busy} act={() => void send()}
      text={!files.length ? t.chooseFiles : !peer ? t.chooseDevice : t.send(files.length)} /></div>}
  </>;
}

const Device = ({ peer, chosen, sub, act, options }: { peer: Peer; chosen?: boolean; sub: string; act: () => void; options: (id: string) => void }) =>
  <div className={`card row device ${chosen ? "on" : ""}`}>
    <button className="row grow plain" aria-pressed={chosen} onClick={act}>
      <span className="ic"><Icon name={kindIcon(peer.kind)} /></span>
      <span className="grow"><b className="cut">{peer.name}</b><span className="sub cut">{sub}</span></span>
      <Ways peer={peer} />
    </button>
    <button className="round" aria-label={t.options(peer.name)} onClick={() => options(peer.id)}><Icon name="more" /></button>
  </div>;

function ReceivedTab({ state, view }: { state: State; view: (view: View) => void }) {
  const [open, setOpen] = useState<string | null>(null);
  const [remove, setRemove] = useState<{ item: Received; name: string } | null>(null);
  const [error, setError] = useState<string | null>(null);
  const files = state.recent.flatMap(item => item.names.map(name => ({ item, name, key: `${item.id}/${name}` })));
  const run = (work: Promise<void>) => void work.then(() => setError(null), code => setError(errorText(code)));
  return <>
    {error && <p className="note bad" role="alert">{error}</p>}
    {!files.length && <p className="empty">{t.noneReceived}</p>}
    {files.map(({ item, name, key }) => <div className="card" key={key}>
      <div className="row">
        <button className="row grow plain" aria-expanded={open === key} onClick={() => setOpen(open === key ? null : key)}>
          <Thumb id={`${key}/${item.time}`} name={name} load={() => api.receivedPicture(item.id, name)} />
          <span className="grow"><span className="cut">{name}</span><span className="sub cut">{t.from(item.from)} · {formatDate(item.time)}</span></span>
          {item.way && <span className="way now" title={t.wayIdle[item.way]}><Icon name={item.way} /></span>}
        </button>
        {isPicture(name) && <button className="round" aria-label={t.enlarge(name)} onClick={() => view({ name, load: () => api.receivedPicture(item.id, name) })}><Icon name="expand" /></button>}
      </div>
      {open === key && <div className="options">
        <Go icon="open" text={t.open} act={() => run(api.open(item.id, name, false))} />
        <Go icon="folder" text={t.inFolder} act={() => run(api.open(item.id, name, true))} />
        <Go icon="trash" text={t.remove} act={() => setRemove({ item, name })} />
      </div>}
    </div>)}
    {remove && <Ask danger title={t.removeTitle(remove.name)} body={t.removeBody} yes={t.remove} act={() => api.remove(remove.item.id, remove.name)} close={() => setRemove(null)} />}
  </>;
}

/** A switch that asks for its value and changes it with the same call. */
function Switch({ text, hint, call }: { text: string; hint: string; call: (on?: boolean) => Promise<boolean> }) {
  const [on, setOn] = useState<boolean | null>(null);
  const ask = (value?: boolean) => void call(value).then(setOn, error => { console.error(error); if (value !== undefined) ask(); });
  useEffect(() => ask(), []);
  return <label className="card row switch">
    <span className="grow">{text}<span className="sub">{hint}</span></span>
    <input type="checkbox" checked={on ?? false} disabled={on === null} onChange={event => ask(event.currentTarget.checked)} /><i />
  </label>;
}

/** Hop itself. Once it is off, the window only shows how to turn it on. */
function TurnOff({ busy }: { busy: boolean }) {
  const [ask, setAsk] = useState(false);
  const off = () => api.turn(false);
  return <>
    <label className="card row switch">
      <span className="grow">{t.hop}<span className="sub">{t.hopHint}</span></span>
      <input type="checkbox" checked onChange={event => { event.currentTarget.checked = true; if (busy) setAsk(true); else void off(); }} /><i />
    </label>
    {ask && <Ask danger title={t.turnOffTitle} body={t.turnOffBody} yes={t.turnOff} act={off} close={() => setAsk(false)} />}
  </>;
}

function DevicesTab({ state, link, options }: { state: State; link: () => void; options: (id: string) => void }) {
  return <>
    {!state.peers.length && <p className="sub">{t.noDevices}</p>}
    {state.peers.map(peer => <Device key={peer.id} peer={peer} sub={t.uses[peer.use]} act={() => options(peer.id)} options={options} />)}
    <Go icon="add" text={t.link} main={!state.peers.length} act={link} />
    {!state.bluetooth.ready && <p className="note">{t.noBluetooth}</p>}
    <Switch text={t.notices} hint={t.noticesHint} call={api.notices} />
    <Switch text={t.autostart} hint={t.autostartHint} call={api.autostart} />
    {linux && <TurnOff busy={state.receiving.length > 0 || ["connecting", "running"].includes(state.sending?.state ?? "")} />}
  </>;
}

const USES: [Use, IconName][] = [["auto", "swap"], ["wifi", "wifi"], ["bluetooth", "bluetooth"]];

function Settings({ peer, close, prepare }: { peer: Peer; close: () => void; prepare: () => Promise<void> }) {
  const [unlink, setUnlink] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const start = () => void prepare().then(() => setError(null), code => setError(errorText(code)));
  return <>
    <div className="row title"><button className="round" aria-label={t.back} onClick={close}><Icon name="back" /></button><h1 className="cut">{peer.name}</h1></div>
    <h2>{t.connection}</h2>
    <div role="radiogroup">{USES.map(([use, icon]) => <button key={use} role="radio" aria-checked={peer.use === use} className={`card row device ${peer.use === use ? "on" : ""}`} onClick={() => void api.choose(peer.id, use)}>
      <span className="ic"><Icon name={icon} /></span><span className="grow"><b>{t.uses[use]}</b><span className="sub">{t.usesHint[use]}</span></span>{peer.use === use && <span className="way now"><Icon name="check" /></span>}
    </button>)}</div>
    <p className="sub">{peer.told ? t.usedByBoth : t.notTold(peer.name)}</p>
    {!peer.bonded && <div className="card"><p className="sub">{t.notBonded} {peer.kind === "android" ? "" : t.prepareDeck}</p>{error && <p className="note bad" role="alert">{error}</p>}<Go icon="bluetooth" text={t.prepare} act={start} /></div>}
    <Go text={t.unlink} act={() => setUnlink(true)} />
    {unlink && <Ask danger title={t.unlinkTitle(peer.name)} body={t.unlinkBody} yes={t.unlink} act={() => api.forget(peer.id).then(close)} close={() => setUnlink(false)} />}
  </>;
}

function Link({ linking, address, phone }: { linking: Linking; address: string | null; phone: boolean }) {
  const [typing, setTyping] = useState(false);
  const [typed, setTyped] = useState("");
  const [bad, setBad] = useState(false);
  const connect = (event: Event) => { event.preventDefault(); void api.pairWith(typed.trim()).then(() => setBad(false), () => setBad(true)); };
  const inside = () => {
    switch (linking.stage) {
      case "search": return <>
        <p className="sub">{phone ? t.prepareFromPhone : t.linkHint}</p>
        {linking.found.map(one => <button key={one.id} className="card row device" onClick={() => void api.pick(one.id)}>
          <span className="ic"><Icon name={kindIcon(one.kind)} /></span><span className="grow"><b className="cut">{one.name}</b><span className="sub">{[one.address && "WiFi", one.bluetooth && "Bluetooth"].filter(Boolean).join(" · ")}</span></span>
        </button>)}
        {!linking.found.length && !phone && <p className="empty">{linking.looking ? t.looking : t.noneFound}</p>}
        <Go icon="refresh" text={linking.looking ? t.looking : t.again} off={linking.looking} act={() => void api.search()} />
        {typing ? <form className="card" onSubmit={connect}>
          <input type="text" value={typed} placeholder={t.address} aria-label={t.address} autoFocus onInput={event => setTyped(event.currentTarget.value)} />
          {bad && <p className="note bad" role="alert">{t.badAddress}</p>}<button className="go">{t.connect}</button>
        </form> : <button className="text wide" onClick={() => setTyping(true)}>{t.typeIt}</button>}
        {address && <p className="sub center">{t.thisPc(address)}</p>}
      </>;
      case "wait": return <><p className="empty">{linking.closed ? t.openIt : t.wait}</p><Go text={t.cancel} act={() => void api.stopLinking()} /></>;
      case "code": case "bluetooth": return <>
        <p className="center">{linking.stage === "code" ? t.linkWith(linking.name) : t.prepare}</p>
        <div className="code">{linking.code.slice(0, 3)} {linking.code.slice(3)}</div>
        <p className="sub center">{t.sameNumber}</p>
        <Go main icon="check" text={t.yes} act={() => void api.answer(true)} /><Go text={t.no} act={() => void api.answer(false)} />
      </>;
      case "done": return <><p className="empty"><span className="way now"><Icon name="check" size={32} /></span><br />{t.linked(linking.name)}</p>{linking.kind === "android" && <p className="sub">{t.prepareFromPhone}</p>}<Go main text={t.ok} act={() => void api.stopLinking()} /></>;
      case "failed": return <><p className="empty">{t.notLinked}<br /><span className="sub">{errorText(linking.error)}</span></p><Go main icon="refresh" text={t.again} act={() => void api.startLinking()} /></>;
    }
  };
  return <><div className="row title"><button className="round" aria-label={t.back} onClick={() => void api.stopLinking()}><Icon name="back" /></button><h1>{t.linkTitle}</h1></div>{inside()}</>;
}

function App() {
  const [state, setState] = useState<State | Off | null>(null);
  const [tab, setTab] = useState(0);
  const [device, setDevice] = useState<string | null>(null);
  const [phone, setPhone] = useState(false);          // linking only to prepare Bluetooth with a phone that is already saved
  const [files, setFiles] = useState<Chosen[]>([]);
  const [view, setView] = useState<View | null>(null);
  const [over, setOver] = useState(false);
  const [said, setSaid] = useState<string | null>(null);

  useEffect(() => {
    let timer = 0;
    const look = async () => {
      let next = 1000;
      if (!document.hidden) try {
        const now = await api.state();
        setState(now);
        if (now.on && (now.linking || now.sending || now.receiving.length)) next = 300;
      } catch (error) { console.error(error); }
      timer = window.setTimeout(look, next);
    };
    void look();
    return () => clearTimeout(timer);
  }, []);

  const add = async (paths: string[]) => {
    const found = await api.describe(paths);
    setSaid(found.length < paths.length ? t.foldersNo : null);
    setFiles(old => [...old, ...found.filter(file => !old.some(other => other.path === file.path))]);
    setTab(0);
    setDevice(null);
  };
  useEffect(() => {
    const stop = getCurrentWebview().onDragDropEvent(({ payload }) => {
      setOver(payload.type === "enter" || payload.type === "over");
      if (payload.type === "drop") void add(payload.paths);
    });
    return () => void stop.then(end => end());
  }, []);

  if (!state) return null;
  if (!state.on) return <main>
    <div className="empty"><h1>{t.offTitle}</h1><p className="sub">{t.offBody}</p></div>
    <Go main icon="power" text={t.turnOn} act={() => void api.turn(true)} />
  </main>;
  const peer = state.peers.find(one => one.id === device);
  const link = () => { setPhone(false); void api.startLinking(); };
  const jobs = <>{state.sending && <Progress key={state.sending.id} job={state.sending} sent />}{state.receiving.map(job => <Progress key={job.id} job={job} sent={false} />)}</>;
  return <main>
    {over && <div className="veil dropping"><Icon name="upload" size={44} />{t.dropNow}</div>}
    {state.linking ? <Link linking={state.linking} address={state.address} phone={phone} />
      : peer ? <Settings peer={peer} close={() => setDevice(null)} prepare={() => { if (peer.kind !== "android") return api.prepare(peer.id); setPhone(true); return api.startLinking(); }} />
      : <>
        <div className="tabs" role="tablist" style={{ "--at": tab }}>{t.tabs.map((name, at) => <button key={name} role="tab" aria-selected={tab === at} onClick={() => setTab(at)}>{name}</button>)}</div>
        {state.wifi_error && <p className="note bad" role="alert">{t.noWifi}</p>}
        {said && <p className="note" role="alert">{said}</p>}
        {jobs}
        {tab === 0 ? <SendTab state={state} files={files} add={paths => void add(paths)} change={files => { setSaid(null); setFiles(files); }} view={setView} link={link} options={setDevice} />
          : tab === 1 ? <ReceivedTab state={state} view={setView} /> : <DevicesTab state={state} link={link} options={setDevice} />}
      </>}
    {view && <Viewer {...view} close={() => setView(null)} />}
  </main>;
}

addEventListener("contextmenu", event => { if (!(event.target instanceof HTMLInputElement)) event.preventDefault(); });
render(<App />, document.getElementById("app")!);
