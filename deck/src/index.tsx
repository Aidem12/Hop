import { addEventListener, definePlugin, removeEventListener, toaster } from "@decky/api";
import { staticClasses } from "@decky/ui";
import { errorText, loadSteamLanguage, strings } from "./i18n";
import { Logo } from "./logo";
import { Panel } from "./panel";

function toast(direction: "sent" | "received", state: string, items: number, name: string, single: string, error: string) {
  const t = strings();
  if (state === "cancelled" && direction === "sent") return;     // the person did it here
  const what = single || t.from(name, items);
  if (state === "done") {
    toaster.toast(direction === "sent" ? { title: t.sent(name), body: single || t.selected(items) }
      : { title: t.received, body: single ? `${single} · ${t.from(name, 1)}` : what });
  } else {
    toaster.toast({ title: direction === "sent" ? t.notSent(name) : t.notReceived,
      body: state === "cancelled" ? t.cancelled : errorText(error) });
  }
}

export default definePlugin(() => {
  void loadSteamLanguage();
  const listener = addEventListener<["sent" | "received", string, number, string, string, string]>("transfer_finished", toast);
  return {
    name: "Hop",
    titleView: <div className={staticClasses.Title}>Hop</div>,
    content: <Panel />,
    icon: <Logo />,
    onDismount() { removeEventListener("transfer_finished", listener); },
  };
});
