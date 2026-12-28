// The installer's window on Linux, which also takes Hop out. See src-tauri/src/install.rs.
import { useState } from "preact/hooks";
import { api, type Setup } from "./api";
import { t } from "./i18n";
import { Go, Icon } from "./icons";

type Step = "ask" | "remove" | "installing" | "removing" | "ready" | "removed";
const text = t.setup;
const pause = (time: number) => new Promise(done => setTimeout(done, time));

export function Installer({ remove, version, installed, offer }: Setup) {
  const [step, setStep] = useState<Step>(remove ? "remove" : "ask");
  const [error, setError] = useState<string | null>(null);

  const run = async (now: Step, work: () => Promise<void>, then: Step, end: () => Promise<void>) => {
    const before = step;
    setError(null);
    setStep(now);
    try {
      await work();
      setStep(then);
      await pause(1200);
      await end();
    } catch (why) {
      setError(why === "open" ? text.open : text.failed(String(why)));
      setStep(before);
    }
  };
  const done = (what: string) => <div className="empty" role="status"><span className="way now"><Icon name="check" size={32} /></span><h1>{what}</h1></div>;
  const failed = error && <p className="note bad" role="alert">{error}</p>;

  const inside = () => {
    if (step === "installing" || step === "removing") return <div className="empty" role="status"><h1>{text[step]}</h1></div>;
    if (step === "ready") return done(text.ready);
    if (step === "removed") return done(text.removed);
    if (step === "remove") return installed === null ? <><div className="empty"><h1>{text.none}</h1></div><Go text={t.close} act={() => void api.quit()} /></> : <>
      <div className="empty"><h1>{text.removeTitle}</h1><p className="sub">{text.removeBody}</p></div>
      {failed}
      <Go main icon="trash" text={text.remove} act={() => void run("removing", api.uninstall, "removed", api.quit)} />
      <Go text={t.cancel} act={() => remove ? void api.quit() : setStep("ask")} />
    </>;
    const kind = offer ?? "new";
    return <>
      <div className="empty"><h1>Hop</h1><p className="sub">{installed && installed !== version ? text.there(version, installed) : text.version(version)}</p></div>
      <p className="sub center">{text.about[kind]} {text.closes}{installed === null && ` ${text.later}`}</p>
      {failed}
      <Go main icon="check" text={text.does[kind]} act={() => void run("installing", api.install, "ready", api.finish)} />
      {installed !== null && <Go icon="trash" text={text.remove} act={() => { setError(null); setStep("remove"); }} />}
    </>;
  };
  return <main>{inside()}</main>;
}
