// Small pictures of the files, and the viewer. What cannot be shown keeps the icon of a file.
import { useEffect, useState } from "preact/hooks";
import { errorText, t } from "./i18n";
import { Icon } from "./icons";

export type Load = () => Promise<ArrayBuffer>;
const SIDE = 96;
const PICTURE = /\.(jpe?g|png|webp|gif|bmp|avif)$/i;
export const isPicture = (name: string) => PICTURE.test(name);

/** By file, so scrolling does not read it again. Null: it has none. */
const small = new Map<string, Promise<string | null>>();

async function shrink(load: Load): Promise<string | null> {
  try {
    const whole = await createImageBitmap(new Blob([await load()]));
    const scale = SIDE / Math.min(whole.width, whole.height);
    const canvas = new OffscreenCanvas(SIDE, SIDE);
    const paint = canvas.getContext("2d")!;
    paint.imageSmoothingQuality = "high";
    paint.drawImage(whole, (SIDE - whole.width * scale) / 2, (SIDE - whole.height * scale) / 2, whole.width * scale, whole.height * scale);
    whole.close();
    return URL.createObjectURL(await canvas.convertToBlob());
  } catch { return null; }
}

/** One at a time: several large photos together take a lot of memory. */
let queue: Promise<unknown> = Promise.resolve();

export function Thumb({ id, name, load }: { id: string; name: string; load: Load }) {
  const [url, setUrl] = useState<string | null>(null);
  useEffect(() => {
    let here = true;
    if (!isPicture(name)) return setUrl(null);
    if (!small.has(id)) small.set(id, queue = queue.then(() => shrink(load)) as Promise<string | null>);
    void small.get(id)!.then(found => here && setUrl(found));
    return () => { here = false; };
  }, [id]);
  return <span className="ic">{url ? <img src={url} alt="" /> : <Icon name="file" />}</span>;
}

export function Viewer({ name, load, close }: { name: string; load: Load; close: () => void }) {
  const [url, setUrl] = useState<string | null>(null);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    let made = "";
    let here = true;
    load().then(data => { if (here) setUrl(made = URL.createObjectURL(new Blob([data]))); }, () => setFailed(true));
    return () => { here = false; if (made) URL.revokeObjectURL(made); };
  }, []);
  return <Dialog close={close}>
    <div className="row head"><b className="cut grow">{name}</b><button className="round" aria-label={t.close} autoFocus onClick={close}><Icon name="close" /></button></div>
    {failed ? <p className="sub">{t.noPicture}</p> : url && <img className="whole" src={url} alt={name} onError={() => setFailed(true)} />}
  </Dialog>;
}

export function Dialog({ close, children }: { close: () => void; children: preact.ComponentChildren }) {
  useEffect(() => {
    const key = (event: KeyboardEvent) => { if (event.key === "Escape") close(); };
    addEventListener("keydown", key);
    return () => removeEventListener("keydown", key);
  }, []);
  return <div className="veil" onClick={event => { if (event.target === event.currentTarget) close(); }}><div className="dialog" role="dialog" aria-modal="true">{children}</div></div>;
}

export function Ask({ title, body, yes, danger, act, close }: { title: string; body: string; yes: string; danger?: boolean; act: () => Promise<void>; close: () => void }) {
  const [error, setError] = useState<string | null>(null);
  return <Dialog close={close}>
    <b>{title}</b>
    <p className="sub">{error ?? body}</p>
    <div className="pair">
      <button className="go no" autoFocus onClick={close}>{t.cancel}</button>
      <button className={`go ${danger ? "bad" : ""}`} onClick={() => act().then(close, code => setError(errorText(code)))}>{yes}</button>
    </div>
  </Dialog>;
}
