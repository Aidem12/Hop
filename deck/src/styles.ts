// The look: dark and rounded like FileTree and Waves, in green. Steam adds "hp-focus" to the focused item.
export const GREEN = "#5dcaa5";
export const RED = "#ff7a70";
const EASE = "cubic-bezier(.2, .8, .2, 1)";

export const CSS = `
.hp, .hp * { box-sizing: border-box; }
.hp { width: 100%; padding: 0 12px 12px; color: #fff; font-size: 14px; line-height: 1.3; }
.hp svg { flex: none; }
.hp-cut { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; }
.hp-dim { color: rgba(235, 235, 245, .62); font-size: 12px; }
.hp-title { font-size: 17px; font-weight: 700; }
.hp-caption { margin: 14px 4px 0; font-size: 12px; font-weight: 700; color: rgba(235, 235, 245, .62); }
.hp-card { display: flex; align-items: center; gap: 11px; width: 100%; min-height: 54px; margin-top: 8px; padding: 9px 11px;
  border-radius: 14px; background: rgba(255, 255, 255, .07); transition: background .15s; }
.hp-card > .hp-main { flex: 1; min-width: 0; }
.hp-main > :first-child { font-weight: 600; }
.hp-tabs { position: relative; display: flex; padding: 2px; margin-bottom: 12px; border-radius: 10px; background: rgba(118, 118, 128, .24); }
.hp-thumb { position: absolute; top: 2px; bottom: 2px; left: 2px; border-radius: 8px; background: rgba(255, 255, 255, .22);
  transition: transform .28s ${EASE}; }
.hp-tab { position: relative; flex: 1 1 0; min-width: 0; height: 30px; display: flex; align-items: center; justify-content: center;
  border-radius: 8px; font-size: 13px; font-weight: 600; color: rgba(235, 235, 245, .7); }
.hp-tab.hp-chosen { color: #fff; }
.hp-tab.hp-focus { box-shadow: 0 0 0 2px #fff; }
.hp-row { display: flex; gap: 6px; }
.hp-row > .hp-card { width: auto; flex: 1; min-width: 0; }
.hp-row > .hp-side { flex: none; justify-content: center; width: 42px; padding: 0; }
.hp-icon { display: grid; place-items: center; flex: none; width: 34px; height: 34px; border-radius: 10px;
  background: rgba(255, 255, 255, .1); }
.hp-photo { width: 60px; height: 38px; overflow: hidden; }
.hp-photo img { display: block; width: 100%; height: 100%; object-fit: cover; }
.hp-full { display: grid; place-items: center; min-height: 120px; margin-top: 10px; border-radius: 12px; overflow: hidden; background: rgba(0, 0, 0, .35); }
.hp-full img { display: block; max-width: 100%; max-height: calc(100vh - 160px); object-fit: contain; }   /* whole, without scrolling */
.hp-top { display: flex; align-items: center; gap: 10px; }
.hp-top > .hp-btn { flex: none; width: 46px; margin-top: 0; }
.hp-on { box-shadow: inset 0 0 0 1.5px ${GREEN}; }
.hp-card.hp-focus { background: rgba(255, 255, 255, .16); box-shadow: 0 0 0 2px #fff; }
.hp-btn { display: flex; align-items: center; justify-content: center; gap: 7px; height: 38px; margin-top: 10px;
  border-radius: 19px; background: rgba(255, 255, 255, .14); font-weight: 600; font-size: 13px; }
.hp-btn.hp-go { background: ${GREEN}; color: #04342c; }
.hp-btn.hp-focus { box-shadow: 0 0 0 2px #0b0b0d, 0 0 0 4px #fff; }
.hp-pressed { animation: hp-press .3s ${EASE}; }
@keyframes hp-press { 40% { transform: scale(.96); } }
.hp-track { height: 5px; margin: 10px 0 6px; border-radius: 3px; background: rgba(255, 255, 255, .16); overflow: hidden; }
.hp-track i { display: block; height: 100%; background: ${GREEN}; transform-origin: left; transition: transform .6s linear; }
.hp-switch { flex: none; width: 40px; height: 24px; padding: 3px; border-radius: 12px; background: rgba(118, 118, 128, .5); transition: background .15s; }
.hp-switch i { display: block; width: 18px; height: 18px; border-radius: 9px; background: #fff; transition: transform .2s ${EASE}; }
.hp-switch.hp-yes { background: ${GREEN}; }
.hp-switch.hp-yes i { transform: translateX(16px); }
.hp-ways { display: flex; flex-wrap: wrap; gap: 6px; }
.hp-main .hp-pill { margin-top: 3px; }
.hp-pill { display: inline-flex; align-items: center; gap: 5px; padding: 3px 9px; border-radius: 12px; font-size: 12px;
  background: #085041; color: #9fe1cb; }
.hp-pill.hp-idle { background: rgba(255, 255, 255, .1); color: rgba(235, 235, 245, .6); }
.hp-pill.hp-off { background: #5a1f1b; color: #ffb4ad; }
.hp-code { margin: 14px 0 8px; text-align: center; font-size: 32px; font-weight: 700; letter-spacing: 5px; }
.hp-note { margin-top: 10px; padding: 9px 11px; border-radius: 12px; background: rgba(255, 255, 255, .07);
  font-size: 12px; color: rgba(235, 235, 245, .75); }
.hp-job { padding: 12px; margin-bottom: 10px; border-radius: 16px; background: rgba(255, 255, 255, .09); }
`;
