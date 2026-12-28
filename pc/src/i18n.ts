// User-facing text, in the language of the system. Without a translation, English is used.
import type { Use } from "./api";

const en = {
  tabs: ["Send", "Received", "Devices"], drop: "Drop your files here", dropHint: "or click to choose them", dropNow: "Drop them to add them", addMore: "Add more", clearAll: "Remove all",
  chosen: (n: number, size: string) => `${n === 1 ? "1 file" : `${n} files`} · ${size}`, removeOne: (name: string) => `Remove ${name}`, seeAll: (n: number) => `See all (${n})`, seeLess: "See less",
  sendTo: "Send to", choose: "Click to choose", isChosen: "Chosen", send: (n: number) => n === 1 ? "Send (1 file)" : `Send (${n} files)`,
  chooseFiles: "Choose files first", chooseDevice: "Choose the device", foldersNo: "Folders cannot be sent, only files.",
  noDevices: "Link your phone or your Deck to begin. It stays saved.", link: "Link another device", noneReceived: "What you receive appears here. The files are in Downloads.",
  sending: (name: string) => `Sending to ${name}`, receiving: (name: string) => `Receiving from ${name}`, connecting: "Looking for the device…", of: (a: string, b: string) => `${a} of ${b}`,
  cancel: "Cancel", ok: "Done", close: "Close", back: "Back", overBluetooth: "WiFi does not answer. Going on over Bluetooth.", waiting: "Connection lost. Waiting for it to come back.",
  sent: (name: string) => `Sent to ${name}`, notSent: (name: string) => `Not sent to ${name}`, cancelled: "Cancelled", from: (name: string) => `From ${name}`,
  enlarge: (name: string) => `Enlarge ${name}`, noPicture: "The picture cannot be shown.", open: "Open", inFolder: "Show in folder", remove: "Delete",
  removeTitle: (name: string) => `Delete ${name}?`, removeBody: "It goes to this PC's Recycle Bin.", options: (name: string) => `Options for ${name}`,
  connection: "Connection", uses: { auto: "Automatic", wifi: "WiFi", bluetooth: "Bluetooth" } as Record<Use, string>,
  usesHint: { auto: "WiFi, or else Bluetooth", wifi: "Never Bluetooth", bluetooth: "Slower, without WiFi" } as Record<Use, string>,
  usedByBoth: "Both devices use it: if you change it on one, it changes on the other.", notTold: (name: string) => `${name} does not know yet. It will change there once it answers.`,
  wayNow: { wifi: "Ready over WiFi", bluetooth: "Ready over Bluetooth" }, wayOff: { wifi: "WiFi does not answer", bluetooth: "Bluetooth is off or does not answer" }, wayIdle: { wifi: "WiFi", bluetooth: "Bluetooth" },
  notBonded: "Bluetooth is not ready with this device yet. Hop uses it when WiFi fails. You only do this once.", prepare: "Prepare Bluetooth",
  prepareFromPhone: "Leave this screen open and press Prepare Bluetooth in Hop on the phone.", prepareDeck: "Open Link another device in Hop on the other device, and press here.",
  unlink: "Unlink", unlinkTitle: (name: string) => `Unlink ${name}?`, unlinkBody: "It will not be able to send you files until you link it again.",
  linkTitle: "Link a device", linkHint: "Open Hop on the other device and choose Link too. It shows up here over WiFi or Bluetooth.", again: "Search again", looking: "Searching…", noneFound: "Nothing found yet.",
  typeIt: "Not in the list? Type its address", address: "Address, like 192.168.1.20", badAddress: "Type an address like 192.168.1.20", connect: "Connect", thisPc: (ip: string) => `This PC: ${ip}`,
  sameNumber: "Is it the same number on the other device?", linkWith: (name: string) => `Link with ${name}`, yes: "Yes, it is the same", no: "No", wait: "Waiting for the other device…", openIt: "Now open Link in Hop on the other device. It goes on by itself.",
  linked: (name: string) => `${name} is ready`, notLinked: "It was not linked", notices: "Notifications", noticesHint: "When files arrive or finish sending.", hop: "Hop on", hopHint: "On a Steam Deck, turn it off before going back to Gaming Mode: the plugin and this app cannot be on at the same time.",
  offTitle: "Hop is off", offBody: "It does not send or receive, and the plugin of a Steam Deck can be used. It stays off until you turn it on here. Closing this window quits Hop.",
  turnOn: "Turn on", turnOff: "Turn off", turnOffTitle: "Turn Hop off?", turnOffBody: "What is being sent or received now will be cancelled.",
  autostart: "Start with Windows", autostartHint: "Hop waits in the tray, ready to receive.",
  noBluetooth: "Bluetooth is off or not available: only WiFi will be used.", noWifi: "Hop cannot receive over WiFi: is it open twice?",
  errors: {
    unreachable: "It does not answer over WiFi or Bluetooth. Open Hop on it and wake it up.",
    only_wifi: "It does not answer over WiFi, the only way chosen in its settings.", only_bluetooth: "It does not answer over Bluetooth, the only way chosen in its settings.",
    lost: "The connection was lost.", no_space: "There is not enough free space.", io: "The disk gave an error.", changed: "The file changed while it was being sent.",
    not_found: "The file is no longer there.", not_file: "Only files can be sent, not folders.", too_many: "Too many files at once.", replaced: "That file is no longer the one you received, so it was not deleted.",
    not_deleted: "Windows did not allow deleting it. Is it open?", damaged: "The file arrived damaged. Try again.", version: "Update Hop on both devices.", busy: "Another transfer is running.",
    pair_refused: "The numbers were not confirmed on both devices.", pair_closed: "Open Link on the other device too.", not_paired: "Link the device again.", cancelled: "Cancelled.",
    not_bonded: "Bluetooth could not be prepared. Open Link on the other device and try again.", no_address: "The other device did not say its Bluetooth address. Link it again.",
  } as Record<string, string>,
  unknown: "Something went wrong.",
  setup: {
    version: (version: string) => `Version ${version}`, there: (version: string, there: string) => `Version ${version} · you have ${there}`,
    about: {
      new: "Hop will be in your applications menu. No password is needed.", update: "It takes the place of the one you have. Your linked devices and options stay.",
      changes: "It is the same version you have, from another build. Your linked devices and options stay.", same: "You already have exactly this one.",
      older: "You have a newer version. If you go on, you go back to this one.",
    },
    closes: "If Hop is open, it closes for a moment.", later: "Afterwards you can delete this file.",
    does: { new: "Install", update: "Update", changes: "Update", same: "Install again", older: "Install this version" }, installing: "Installing…", removing: "Uninstalling…", ready: "Done. Opening Hop…",
    remove: "Uninstall", removeTitle: "Uninstall Hop?", removeBody: "The files you received, your linked devices and your options are not deleted.", removed: "Hop was uninstalled.", none: "Hop is not installed.",
    open: "Hop is still open. Close it and try again.", failed: (why: string) => `It could not be finished: ${why}`,
  },
};
type Strings = typeof en;

const es: Strings = {
  tabs: ["Enviar", "Recibidos", "Equipos"], drop: "Suelta aquí los archivos", dropHint: "o haz clic para elegirlos", dropNow: "Suéltalos para agregarlos", addMore: "Agregar más", clearAll: "Quitar todos",
  chosen: (n, size) => `${n === 1 ? "1 archivo" : `${n} archivos`} · ${size}`, removeOne: name => `Quitar ${name}`, seeAll: n => `Ver todos (${n})`, seeLess: "Ver menos",
  sendTo: "Enviar a", choose: "Haz clic para elegir", isChosen: "Elegido", send: n => n === 1 ? "Enviar (1 archivo)" : `Enviar (${n} archivos)`,
  chooseFiles: "Primero elige archivos", chooseDevice: "Elige el equipo", foldersNo: "No se pueden enviar carpetas, solo archivos.",
  noDevices: "Vincula tu celular o tu Deck para empezar. Queda guardado.", link: "Vincular otro equipo", noneReceived: "Aquí aparece lo que recibas. Los archivos quedan en Descargas.",
  sending: name => `Enviando a ${name}`, receiving: name => `Recibiendo de ${name}`, connecting: "Buscando el equipo…", of: (a, b) => `${a} de ${b}`,
  cancel: "Cancelar", ok: "Listo", close: "Cerrar", back: "Volver", overBluetooth: "El WiFi no responde. Sigue por Bluetooth.", waiting: "Se perdió la conexión. Esperando a que vuelva.",
  sent: name => `Enviado a ${name}`, notSent: name => `No se envió a ${name}`, cancelled: "Cancelado", from: name => `De ${name}`,
  enlarge: name => `Ampliar ${name}`, noPicture: "No se puede mostrar la imagen.", open: "Abrir", inFolder: "Mostrar en la carpeta", remove: "Borrar",
  removeTitle: name => `¿Borrar ${name}?`, removeBody: "Se va a la Papelera de reciclaje de esta PC.", options: name => `Opciones de ${name}`,
  connection: "Conexión", uses: { auto: "Automática", wifi: "WiFi", bluetooth: "Bluetooth" }, usesHint: { auto: "WiFi y, si falla, Bluetooth", wifi: "Nunca Bluetooth", bluetooth: "Más lento, sin WiFi" },
  usedByBoth: "Lo usan los dos equipos: si lo cambias en uno, cambia en el otro.", notTold: name => `${name} aún no lo sabe. Cambiará allí cuando responda.`,
  wayNow: { wifi: "Listo por WiFi", bluetooth: "Listo por Bluetooth" }, wayOff: { wifi: "El WiFi no responde", bluetooth: "El Bluetooth está apagado o no responde" }, wayIdle: { wifi: "WiFi", bluetooth: "Bluetooth" },
  notBonded: "Falta preparar el Bluetooth con este equipo. Es lo que usa Hop cuando falla el WiFi. Solo se hace una vez.", prepare: "Preparar Bluetooth",
  prepareFromPhone: "Deja esta pantalla abierta y pulsa Preparar Bluetooth en Hop, en el celular.", prepareDeck: "Abre Vincular otro equipo en Hop, en el otro equipo, y pulsa aquí.",
  unlink: "Desvincular", unlinkTitle: name => `¿Desvincular ${name}?`, unlinkBody: "No podrá enviarte archivos hasta que lo vincules de nuevo.",
  linkTitle: "Vincular un equipo", linkHint: "Abre Hop en el otro equipo y elige Vincular también. Aparecerá aquí por WiFi o por Bluetooth.", again: "Buscar de nuevo", looking: "Buscando…", noneFound: "Aún no aparece ninguno.",
  typeIt: "No aparece: escribir su dirección", address: "Dirección, como 192.168.1.20", badAddress: "Escribe una dirección como 192.168.1.20", connect: "Conectar", thisPc: ip => `Esta PC: ${ip}`,
  sameNumber: "¿Sale el mismo número en el otro equipo?", linkWith: name => `Vincular con ${name}`, yes: "Sí, es el mismo", no: "No", wait: "Esperando al otro equipo…", openIt: "Ahora abre Vincular en Hop, en el otro equipo. Sigue solo.",
  linked: name => `${name} quedó listo`, notLinked: "No se vinculó", notices: "Notificaciones", noticesHint: "Al llegar archivos o terminar un envío.", hop: "Hop activo", hopHint: "En una Steam Deck, apágalo antes de volver al modo juego: el plugin y esta app no pueden estar activos a la vez.",
  offTitle: "Hop está apagado", offBody: "No envía ni recibe, y puedes usar el plugin de la Steam Deck. Seguirá apagado hasta que lo enciendas aquí. Al cerrar esta ventana, Hop se cierra.",
  turnOn: "Encender", turnOff: "Apagar", turnOffTitle: "¿Apagar Hop?", turnOffBody: "Se cancelará lo que se esté enviando o recibiendo.",
  autostart: "Iniciar con Windows", autostartHint: "Hop espera en la bandeja, listo para recibir.",
  noBluetooth: "El Bluetooth está apagado o no está disponible: solo se usará WiFi.", noWifi: "Hop no puede recibir por WiFi: ¿está abierto dos veces?",
  errors: {
    unreachable: "No responde por WiFi ni por Bluetooth. Abre Hop en ese equipo y despiértalo.",
    only_wifi: "No responde por WiFi, la única vía elegida en sus ajustes.", only_bluetooth: "No responde por Bluetooth, la única vía elegida en sus ajustes.",
    lost: "Se perdió la conexión.", no_space: "No hay espacio libre suficiente.", io: "El disco dio un error.", changed: "El archivo cambió mientras se enviaba.",
    not_found: "El archivo ya no está.", not_file: "Solo se pueden enviar archivos, no carpetas.", too_many: "Son demasiados archivos a la vez.", replaced: "Ese archivo ya no es el que recibiste, así que no se borró.",
    not_deleted: "Windows no dejó borrarlo. ¿Está abierto?", damaged: "El archivo llegó dañado. Inténtalo de nuevo.", version: "Actualiza Hop en los dos equipos.", busy: "Hay otro envío en curso.",
    pair_refused: "No se confirmó el número en los dos equipos.", pair_closed: "Abre también Vincular en el otro equipo.", not_paired: "Vincula el equipo de nuevo.", cancelled: "Cancelado.",
    not_bonded: "No se pudo preparar el Bluetooth. Abre Vincular en el otro equipo e inténtalo de nuevo.", no_address: "El otro equipo no dijo su dirección Bluetooth. Vincúlalo de nuevo.",
  },
  unknown: "Algo salió mal.",
  setup: {
    version: version => `Versión ${version}`, there: (version, there) => `Versión ${version} · tienes la ${there}`,
    about: {
      new: "Hop quedará en tu menú de aplicaciones. No hace falta contraseña.", update: "Reemplaza a la que tienes. Tus equipos vinculados y tus ajustes se quedan.",
      changes: "Es la misma versión que tienes, de otra compilación. Tus equipos vinculados y tus ajustes se quedan.", same: "Ya tienes instalada justo esta.",
      older: "Tienes una versión más nueva. Si sigues, volverás a esta.",
    },
    closes: "Si Hop está abierto, se cerrará un momento.", later: "Después puedes borrar este archivo.",
    does: { new: "Instalar", update: "Actualizar", changes: "Actualizar", same: "Instalar de nuevo", older: "Instalar esta versión" }, installing: "Instalando…", removing: "Desinstalando…", ready: "Listo. Abriendo Hop…",
    remove: "Desinstalar", removeTitle: "¿Desinstalar Hop?", removeBody: "No se borran los archivos que recibiste, ni tus equipos vinculados, ni tus ajustes.", removed: "Hop se desinstaló.", none: "Hop no está instalado.",
    open: "Hop sigue abierto. Ciérralo e inténtalo de nuevo.", failed: why => `No se pudo terminar: ${why}`,
  },
};

// The app says it (main.rs), so that the window, the tray and the notices always agree.
const locale = (window as { hopSpanish?: boolean }).hopSpanish ?? /^es\b/i.test(navigator.language) ? "es" : "en";
document.documentElement.lang = locale;
export const t: Strings = locale === "es" ? es : en;
export const linux = /Linux/.test(navigator.userAgent);
if (linux) Object.assign(t, locale === "es"
  ? { removeBody: "Se va a la papelera de esta PC.", noWifi: "Hop no puede recibir por WiFi. Si esto es una Steam Deck, apaga Hop en el plugin, desde el modo juego. Después apaga y enciende este.", autostart: "Iniciar al entrar en la sesión", errors: { ...t.errors, not_deleted: "No se pudo enviar a la papelera." } }
  : { removeBody: "It goes to this PC's trash.", noWifi: "Hop cannot receive over WiFi. If this is a Steam Deck, turn Hop off in the plugin, in Gaming Mode. Then turn this one off and on.", autostart: "Start when you log in", errors: { ...t.errors, not_deleted: "It could not be sent to the trash." } });
export const errorText = (code: unknown) => t.errors[String(code)] ?? t.unknown;

/** "6.8 MB" / "350 KB" */
export function formatBytes(bytes: number): string {
  const units = ["B", "KB", "MB", "GB", "TB"];
  let unit = 0;
  while (bytes >= 1024 && unit < units.length - 1) { bytes /= 1024; unit += 1; }
  return `${bytes.toLocaleString(locale, { maximumFractionDigits: unit >= 2 ? 1 : 0 })} ${units[unit]}`;
}

export const formatDate = (seconds: number) => new Date(seconds * 1000).toLocaleString(locale, { day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" });
