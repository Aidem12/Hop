// User-facing text. The language follows Steam; without a translation, English is used.
import type { Place, Use } from "./api";

const en = {
  choose: "Choose what to send", lastShot: "Latest screenshot", places: {
    shots: "Screenshots", downloads: "Downloads", pictures: "Pictures", documents: "Documents",
  } as Record<Place, string>,
  tabs: ["Send", "Received", "Devices"], savedOne: "Saved", noneReceived: "What you receive appears here. The files are in Downloads.", sendTo: "Send to", pressToSend: "Press A to send", back: "Back", nothingHere: "Nothing here", select: "Select",
  selected: (n: number) => n === 1 ? "1 file chosen" : `${n} files chosen`, clearChoice: "Clear",
  noDevices: "Link your phone or PC to begin. It stays saved.", link: "Link another device", unlink: "Unlink",
  unlinkTitle: (name: string) => `Unlink ${name}?`, unlinkBody: "It will not be able to send you files until you link it again.",
  sending: (name: string) => `Sending to ${name}`, receiving: (name: string) => `Receiving from ${name}`,
  connecting: "Looking for the device…", of: (a: string, b: string) => `${a} of ${b}`, cancel: "Cancel", ok: "Done",
  overBluetooth: "WiFi does not answer. Going on over Bluetooth.", waiting: "Connection lost. Waiting for it to come back.",
  sent: (name: string) => `Sent to ${name}`, notSent: (name: string) => `Not sent to ${name}`, cancelled: "Cancelled",
  received: "Received", from: (name: string, n: number) => n > 1 ? `${n} files from ${name}` : `From ${name}`,
  notReceived: "Not received", inDownloads: "In Downloads",
  enlarge: "Enlarge", noPicture: "The picture cannot be shown.", remove: "Delete", removeTitle: (name: string) => `Delete ${name}?`,
  removeBody: "It is deleted from Downloads on this device. It cannot be undone.", options: "Options",
  notices: "Notifications", noticesHint: "On receiving and sending", turnOn: "Turn on", turnOff: "Turn off",
  hop: "Hop on", hopHint: "Turn it off to use Hop in Desktop Mode", offTitle: "Hop is off", offBody: "It does not send or receive, and Hop for Linux can be used in Desktop Mode. It stays off until you turn it on here.",
  powerOn: "Turn on", powerOff: "Turn off", turnOffTitle: "Turn Hop off?", turnOffBody: "What is being sent or received now will be cancelled.",
  sendBy: "Connection", uses: { auto: "Automatic", wifi: "WiFi", bluetooth: "Bluetooth" } as Record<Use, string>,
  usesHint: { auto: "WiFi, or else Bluetooth", wifi: "Never Bluetooth", bluetooth: "Slower, without WiFi" } as Record<Use, string>,
  usedByBoth: "Both devices use it: if you change it on one, it changes on the other.", notTold: (name: string) => `${name} does not know yet. It will change there once it answers.`,
  notBonded: "Bluetooth is not ready with this device yet: open Link another device here and, on the other one, Prepare Bluetooth.",
  linkTitle: "Link a device", linkHint: "Open Hop on the other device and choose Link too. If it does not show up here, pick the Deck there.", again: "Search again",
  address: (ip: string) => `This Deck: ${ip}`, sameNumber: "Is it the same number on the other device?",
  linkWith: (name: string) => `Link with ${name}`, yes: "Yes, it is the same", no: "No", wait: "Waiting for the other device…", openIt: "Now open Link in Hop on the other device. It goes on by itself.",
  linked: (name: string) => `${name} is saved`, notLinked: "Not linked",
  bond: "Prepare Bluetooth", bondSaved: "Already saved? Keep this screen open, press Prepare Bluetooth on the phone and accept the number here.", bondHint: "For when WiFi fails: press Prepare Bluetooth on the phone now and accept the number here.",
  noBluetooth: "Bluetooth is not available: only WiFi will be used.", noWifi: "Hop cannot receive over WiFi. If Hop for Linux is open in Desktop Mode, turn it off there. Then turn this one off and on.",
  errors: {
    unreachable: "It does not answer over WiFi or Bluetooth. Open Hop on it and wake it up.",
    only_wifi: "It does not answer over WiFi, the only way chosen in its settings.", only_bluetooth: "It does not answer over Bluetooth, the only way chosen in its settings.",
    lost: "The connection was lost.", refused: "The other device refused it.", no_space: "There is not enough free space.",
    changed: "The file changed while it was being sent.", not_found: "The file is no longer there.", replaced: "That file is no longer the one you received, so it was not deleted.",
    damaged: "The file arrived damaged. Try again.", version: "Update Hop on both devices.", busy: "Another transfer is running.",
    pair_refused: "The numbers were not confirmed on both devices.", pair_closed: "Open Link on the other device too.",
    not_paired: "Link the device again.", cancelled: "Cancelled.",
  } as Record<string, string>,
  unknown: "Something went wrong.",
};
type Strings = typeof en;

const es: Strings = {
  choose: "Elige qué enviar", lastShot: "Última captura", places: {
    shots: "Capturas", downloads: "Descargas", pictures: "Imágenes", documents: "Documentos",
  },
  tabs: ["Enviar", "Recibidos", "Equipos"], savedOne: "Guardado", noneReceived: "Aquí aparece lo que recibas. Los archivos quedan en Descargas.", sendTo: "Enviar a", pressToSend: "Pulsa A para enviar", back: "Volver", nothingHere: "No hay nada", select: "Elegir",
  selected: n => n === 1 ? "1 archivo elegido" : `${n} archivos elegidos`, clearChoice: "Quitar",
  noDevices: "Vincula tu celular o tu PC para empezar. Queda guardado.", link: "Vincular otro equipo", unlink: "Desvincular",
  unlinkTitle: name => `¿Desvincular ${name}?`, unlinkBody: "No podrá enviarte archivos hasta que lo vincules de nuevo.",
  sending: name => `Enviando a ${name}`, receiving: name => `Recibiendo de ${name}`,
  connecting: "Buscando el equipo…", of: (a, b) => `${a} de ${b}`, cancel: "Cancelar", ok: "Listo",
  overBluetooth: "El WiFi no responde. Sigue por Bluetooth.", waiting: "Se perdió la conexión. Esperando a que vuelva.",
  sent: name => `Enviado a ${name}`, notSent: name => `No se envió a ${name}`, cancelled: "Cancelado",
  received: "Recibido", from: (name, n) => n > 1 ? `${n} archivos de ${name}` : `De ${name}`,
  notReceived: "No se recibió", inDownloads: "En Descargas",
  enlarge: "Ampliar", noPicture: "No se puede mostrar la imagen.", remove: "Borrar", removeTitle: name => `¿Borrar ${name}?`,
  removeBody: "Se borra de Descargas en este equipo. No se puede deshacer.", options: "Opciones",
  notices: "Notificaciones", noticesHint: "Al recibir y al enviar", turnOn: "Activar", turnOff: "Desactivar",
  hop: "Hop activo", hopHint: "Apágalo para usar Hop en el modo escritorio", offTitle: "Hop está apagado", offBody: "No envía ni recibe, y puedes usar Hop para Linux en el modo escritorio. Seguirá apagado hasta que lo enciendas aquí.",
  powerOn: "Encender", powerOff: "Apagar", turnOffTitle: "¿Apagar Hop?", turnOffBody: "Se cancelará lo que se esté enviando o recibiendo.",
  sendBy: "Conexión", uses: { auto: "Automática", wifi: "WiFi", bluetooth: "Bluetooth" },
  usesHint: { auto: "WiFi y, si falla, Bluetooth", wifi: "Nunca Bluetooth", bluetooth: "Más lento, sin WiFi" },
  usedByBoth: "Lo usan los dos equipos: si lo cambias en uno, cambia en el otro.", notTold: name => `${name} aún no lo sabe. Cambiará allí cuando responda.`,
  notBonded: "Falta preparar el Bluetooth con este equipo: abre aquí Vincular otro equipo y, en el otro, Preparar Bluetooth.",
  linkTitle: "Vincular un equipo", linkHint: "Abre Hop en el otro equipo y elige Vincular también. Si no aparece aquí, elige la Deck desde allí.", again: "Buscar de nuevo",
  address: ip => `Esta Deck: ${ip}`, sameNumber: "¿Sale el mismo número en el otro equipo?",
  linkWith: name => `Vincular con ${name}`, yes: "Sí, es el mismo", no: "No", wait: "Esperando al otro equipo…", openIt: "Ahora abre Vincular en Hop, en el otro equipo. Sigue solo.",
  linked: name => `${name} quedó guardado`, notLinked: "No se vinculó",
  bond: "Preparar Bluetooth", bondSaved: "¿Ya está guardado? Deja esta pantalla abierta, pulsa Preparar Bluetooth en el celular y acepta aquí el número.", bondHint: "Para cuando falle el WiFi: pulsa ahora Preparar Bluetooth en el celular y acepta aquí el número.",
  noBluetooth: "El Bluetooth no está disponible: solo se usará WiFi.", noWifi: "Hop no puede recibir por WiFi. Si Hop para Linux está abierto en el modo escritorio, apágalo allí. Después apaga y enciende este.",
  errors: {
    unreachable: "No responde por WiFi ni por Bluetooth. Abre Hop en ese equipo y despiértalo.",
    only_wifi: "No responde por WiFi, la única vía elegida en sus ajustes.", only_bluetooth: "No responde por Bluetooth, la única vía elegida en sus ajustes.",
    lost: "Se perdió la conexión.", refused: "El otro equipo no lo aceptó.", no_space: "No hay espacio libre suficiente.",
    changed: "El archivo cambió mientras se enviaba.", not_found: "El archivo ya no está.", replaced: "Ese archivo ya no es el que recibiste, así que no se borró.",
    damaged: "El archivo llegó dañado. Inténtalo de nuevo.", version: "Actualiza Hop en los dos equipos.",
    busy: "Hay otro envío en curso.", pair_refused: "No se confirmó el número en los dos equipos.",
    pair_closed: "Abre también Vincular en el otro equipo.", not_paired: "Vincula el equipo de nuevo.", cancelled: "Cancelado.",
  },
  unknown: "Algo salió mal.",
};

let steamLanguage: string | null = null;

/** Steam confirms its language later; until then LocalizationManager, already loaded, is used. */
export async function loadSteamLanguage() {
  try {
    const client = (globalThis as { SteamClient?: { Settings?: { GetCurrentLanguage?: () => Promise<string> } } }).SteamClient;
    const language = await client?.Settings?.GetCurrentLanguage?.();
    if (typeof language === "string") steamLanguage = language;
  } catch { /* the other ways stay in use */ }
}

function locale(): "en" | "es" {
  const steam = (globalThis as { window?: { LocalizationManager?: { m_rgLocalesToUse?: string[] } } })
    .window?.LocalizationManager?.m_rgLocalesToUse?.[0];
  const language = steamLanguage ?? steam ?? (globalThis as { navigator?: { language?: string } }).navigator?.language ?? "";
  return /^(es\b|spanish|latam)/i.test(language) ? "es" : "en";
}

export const strings = (): Strings => locale() === "es" ? es : en;
export const errorText = (code: string | null) => strings().errors[code ?? ""] ?? strings().unknown;

/** "6.8 MB" / "350 KB" */
export function formatBytes(bytes: number): string {
  const units = ["B", "KB", "MB", "GB", "TB"];
  let unit = 0;
  while (bytes >= 1024 && unit < units.length - 1) { bytes /= 1024; unit += 1; }
  return `${bytes.toLocaleString(locale(), { maximumFractionDigits: unit >= 2 ? 1 : 0 })} ${units[unit]}`;
}

export const formatDate = (seconds: number) => new Date(seconds * 1000).toLocaleString(locale(),
  { day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" });
