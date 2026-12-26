import assert from "node:assert/strict";
import test from "node:test";

// Load the built plugin with a simulated Decky. The panel stays unmounted.
const listeners = new Map();
const toasts = [];
const api = {
  _version: 2, callable: () => () => Promise.resolve(null),
  addEventListener(name, fn) { listeners.set(name, fn); return fn; },
  removeEventListener(name) { listeners.delete(name); },
  toaster: { toast: data => toasts.push(`${data.title} | ${data.body}`) },
};
globalThis.window = { __DECKY_SECRET_INTERNALS_DO_NOT_USE_OR_YOU_WILL_BE_FIRED_deckyLoaderAPIInit: { connect: () => api } };
globalThis.SP_REACT = { memo: component => component };
globalThis.SP_JSX = { jsx: (type, props) => ({ type, props }), jsxs: (type, props) => ({ type, props }) };
globalThis.DFL = { staticClasses: { Title: "Title" } };
const { default: load } = await import("../dist/index.js");

test("Spanish of any country, and English for every other language", () => {
  for (const [language, title] of [["spanish", "Enviado a X"], ["latam", "Enviado a X"], ["es-419", "Enviado a X"], ["english", "Sent to X"],
    ["french", "Sent to X"], ["brazilian", "Sent to X"], ["schinese", "Sent to X"], ["est", "Sent to X"]]) {
    globalThis.window.LocalizationManager = { m_rgLocalesToUse: [language] };
    toasts.length = 0;
    const plugin = load();
    listeners.get("transfer_finished")("sent", "done", 1, "X", "a.jpg", "");
    assert.deepEqual(toasts, [`${title} | a.jpg`], language);
    plugin.onDismount();
  }
});

test("toasts in both languages", () => {
  for (const [language, expected] of [
    ["english", ["Sent to Phone | a.jpg", "Received | a.jpg · From PC", "Received | 3 files from PC",
      "Not sent to Phone | There is not enough free space.", "Not received | Something went wrong."]],
    ["latam", ["Enviado a Phone | a.jpg", "Recibido | a.jpg · De PC", "Recibido | 3 archivos de PC",
      "No se envió a Phone | No hay espacio libre suficiente.", "No se recibió | Algo salió mal."]],
  ]) {
    globalThis.window.LocalizationManager = { m_rgLocalesToUse: [language] };
    toasts.length = 0;
    const plugin = load();
    const finished = listeners.get("transfer_finished");
    finished("sent", "done", 1, "Phone", "a.jpg", "");
    finished("received", "done", 1, "PC", "a.jpg", "");
    finished("received", "done", 3, "PC", "", "");
    finished("sent", "failed", 1, "Phone", "a.jpg", "no_space");
    finished("sent", "cancelled", 1, "Phone", "a.jpg", "cancelled");
    finished("received", "failed", 1, "PC", "a.jpg", "strange");
    assert.deepEqual(toasts, expected);
    plugin.onDismount();
    assert.equal(listeners.size, 0);
  }
});
