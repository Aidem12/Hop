import { Spinner } from "@decky/ui";
import { ReactNode, useEffect, useRef, useState } from "react";
import { File, failed, preview, settle } from "./api";

const WIDTH = 120;
const BIG = 40_000;       // characters; Steam's own thumbnails are smaller
export const isPicture = (name: string) => /\.(jpe?g|png|gif|webp)$/i.test(name);
const kept = new Map<string, string | null>();
let last: Promise<unknown> = Promise.resolve();

/** Photos can weigh megabytes: only a small copy is kept. */
const shrink = (url: string) => new Promise<string | null>(done => {
  const image = new Image();
  image.onerror = () => done(null);
  image.onload = () => {
    const canvas = document.createElement("canvas");
    canvas.width = WIDTH;
    canvas.height = Math.max(1, Math.min(WIDTH * 3, Math.round(WIDTH * image.height / image.width)));
    canvas.getContext("2d")?.drawImage(image, 0, 0, canvas.width, canvas.height);
    done(canvas.toDataURL("image/jpeg", .8));
  };
  image.src = url;
});

const load = async (file: File, key: string) => {
  if (kept.has(key)) return;
  const result = await settle(preview(file.place, file.id, false));
  if (failed(result)) return;
  if (kept.size > 200) kept.clear();
  kept.set(key, result.image && result.image.length > BIG ? await shrink(result.image) : result.image);
};

/** The picture of a file, or `children` (its icon) when it has none. Loaded when it is on screen, one at a time. */
export function Preview({ file, children }: { file: File; children: ReactNode }) {
  const key = `${file.place}:${file.id}:${file.modified}`;
  const box = useRef<HTMLDivElement>(null);
  const [, redraw] = useState(0);
  const image = kept.get(key);
  useEffect(() => {
    const element = box.current;
    if (!element || kept.has(key) || !isPicture(file.name)) return;
    let alive = true;
    // The panel lives in another window than this code.
    const Observer = (element.ownerDocument.defaultView as unknown as typeof globalThis).IntersectionObserver;
    const observer = new Observer(entries => {
      if (!entries.some(entry => entry.isIntersecting)) return;
      observer.disconnect();
      last = last.then(() => alive ? load(file, key) : undefined).then(() => { if (alive) redraw(count => count + 1); });
    });
    observer.observe(element);
    return () => { alive = false; observer.disconnect(); };
  }, [key]);
  return <div ref={box} className={image ? "hp-icon hp-photo" : "hp-icon"}>{image ? <img src={image} alt="" /> : children}</div>;
}

/** The whole picture, as wide as the panel. It is not kept: photos can weigh megabytes. */
export function Full({ file, none }: { file: File; none: string }) {
  const [image, setImage] = useState<string | null | undefined>();
  useEffect(() => {
    let alive = true;
    void settle(preview(file.place, file.id, true)).then(result => { if (alive) setImage(failed(result) ? null : result.image); });
    return () => { alive = false; };
  }, [file.place, file.id]);
  return <div className="hp-full">{image ? <img src={image} alt={file.name} onError={() => setImage(null)} />
    : image === null ? <div className="hp-dim">{none}</div> : <Spinner width={28} height={28} />}</div>;
}
