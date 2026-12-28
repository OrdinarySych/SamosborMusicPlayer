(function () {
  "use strict";

  // Exact 25-note chromatic range registered by Samosbor / AriKeys: F#3 (MIDI 54) .. F#5 (MIDI 78)
  const NOTE_NAMES = [
    "F#3", "G3", "G#3", "A3", "A#3", "B3",
    "C4", "C#4", "D4", "D#4", "E4", "F4",
    "F#4", "G4", "G#4", "A4", "A#4", "B4",
    "C5", "C#5", "D5", "D#5", "E5", "F5",
    "F#5"
  ];

  const INSTRUMENTS = {
    guitar: { label: "Гитара «Елисей»", baseMidi: 42, shiftOct: -1, wave: "triangle", decay: 0.75, cutoff: 1900 },
    bass:   { label: "Бас-гитара «Tiner»", baseMidi: 30, shiftOct: -2, wave: "sawtooth", decay: 0.65, cutoff: 650 },
    flute:  { label: "Флейта «фальшь»", baseMidi: 66, shiftOct: 0, wave: "sine", decay: 0.55, cutoff: 3200 },
    piano:  { label: "Пианино", baseMidi: 54, shiftOct: 0, wave: "triangle", decay: 0.9, cutoff: 2600 }
  };

  let activeInstrument = "guitar";
  let audioCtx = null;
  let demoTimer = null;

  const keyEls = new Map();
  const lastNoteEl = document.getElementById("lastNote");
  const instInfoEl = document.getElementById("instInfo");
  const keyboardEl = document.getElementById("pianoKeyboard");

  function ensureAudio() {
    if (!audioCtx) {
      const Ctx = window.AudioContext || window.webkitAudioContext;
      if (Ctx) {
        audioCtx = new Ctx();
      }
    }
    if (audioCtx && audioCtx.state === "suspended") {
      audioCtx.resume().catch(function () {});
    }
    return audioCtx;
  }

  function midiToFreq(midi) {
    return 440 * Math.pow(2, (midi - 69) / 12);
  }

  function playNote(step, opts) {
    const inst = INSTRUMENTS[activeInstrument];
    const midi = 54 + step + inst.shiftOct * 12;
    const freq = midiToFreq(midi);
    const noteName = NOTE_NAMES[step];
    const el = keyEls.get(step);

    if (el) {
      el.classList.add("active");
      window.setTimeout(function () {
        el.classList.remove("active");
      }, (opts && opts.highlightMs) || 220);
    }

    if (lastNoteEl) {
      lastNoteEl.textContent = "Нота: " + noteName + " (шаг " + step + "/24 · " + Math.round(freq) + " Гц)";
    }

    const ctx = ensureAudio();
    if (!ctx) return;

    const now = ctx.currentTime;
    const osc = ctx.createOscillator();
    const osc2 = ctx.createOscillator();
    const filter = ctx.createBiquadFilter();
    const gain = ctx.createGain();

    osc.type = inst.wave;
    osc.frequency.setValueAtTime(freq, now);

    osc2.type = activeInstrument === "flute" ? "sine" : "triangle";
    osc2.frequency.setValueAtTime(activeInstrument === "flute" ? freq * 2 : freq, now);

    filter.type = "lowpass";
    filter.frequency.setValueAtTime(inst.cutoff, now);
    filter.frequency.exponentialRampToValueAtTime(Math.max(220, inst.cutoff * 0.35), now + inst.decay);

    const peak = activeInstrument === "bass" ? 0.22 : activeInstrument === "flute" ? 0.14 : 0.18;
    const attack = activeInstrument === "flute" ? 0.045 : 0.008;

    gain.gain.setValueAtTime(0.0001, now);
    gain.gain.linearRampToValueAtTime(peak, now + attack);
    gain.gain.exponentialRampToValueAtTime(0.0001, now + inst.decay);

    osc.connect(filter);
    const subGain = ctx.createGain();
    subGain.gain.value = activeInstrument === "flute" ? 0.12 : 0.35;
    osc2.connect(subGain);
    subGain.connect(filter);

    filter.connect(gain);
    gain.connect(ctx.destination);

    osc.start(now);
    osc2.start(now);
    osc.stop(now + inst.decay + 0.03);
    osc2.stop(now + inst.decay + 0.03);
  }

  function buildKeyboard() {
    if (!keyboardEl) return;

    const whiteIndices = [];
    for (let i = 0; i < NOTE_NAMES.length; i++) {
      if (!NOTE_NAMES[i].includes("#")) {
        whiteIndices.push(i);
      }
    }

    const whiteCount = whiteIndices.length; // 14 white keys: G3..F5
    const whiteWidthPct = 100 / whiteCount;

    // Create white keys
    whiteIndices.forEach(function (step) {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "key-white";
      btn.textContent = NOTE_NAMES[step];
      btn.setAttribute("aria-label", "Нота " + NOTE_NAMES[step]);
      btn.addEventListener("pointerdown", function (e) {
        e.preventDefault();
        playNote(step);
      });
      keyboardEl.appendChild(btn);
      keyEls.set(step, btn);
    });

    // Create black keys accurately positioned at white-key boundaries
    const blackWidthPct = whiteWidthPct * 0.62;
    for (let i = 0; i < NOTE_NAMES.length; i++) {
      if (!NOTE_NAMES[i].includes("#")) continue;

      let whitesBefore = 0;
      for (let j = 0; j < i; j++) {
        if (!NOTE_NAMES[j].includes("#")) whitesBefore++;
      }

      let leftPct;
      if (whitesBefore === 0) {
        // Leading F#3 sits on the left edge
        leftPct = 0;
      } else if (whitesBefore === whiteCount) {
        // Trailing F#5 sits on the right edge
        leftPct = 100 - blackWidthPct;
      } else {
        leftPct = whitesBefore * whiteWidthPct - blackWidthPct / 2;
      }

      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "key-black";
      btn.style.left = leftPct.toFixed(3) + "%";
      btn.style.width = blackWidthPct.toFixed(3) + "%";
      btn.textContent = NOTE_NAMES[i];
      btn.setAttribute("aria-label", "Нота " + NOTE_NAMES[i]);
      btn.addEventListener("pointerdown", function (e) {
        e.preventDefault();
        e.stopPropagation();
        playNote(i);
      });
      keyboardEl.appendChild(btn);
      keyEls.set(i, btn);
    }
  }

  function updateInstInfo() {
    if (!instInfoEl) return;
    const inst = INSTRUMENTS[activeInstrument];
    instInfoEl.textContent = inst.label + " · baseMidi " + inst.baseMidi + " · 25 нот (F#3–F#5)";
  }

  function bindInstrumentButtons() {
    const buttons = document.querySelectorAll(".inst-btn");
    buttons.forEach(function (btn) {
      btn.addEventListener("click", function () {
        const inst = btn.getAttribute("data-inst");
        if (!INSTRUMENTS[inst]) return;
        activeInstrument = inst;
        buttons.forEach(function (b) {
          b.classList.toggle("active", b === btn);
        });
        updateInstInfo();
      });
    });

    const demoBtn = document.getElementById("playDemo");
    if (demoBtn) {
      demoBtn.addEventListener("click", function () {
        if (demoTimer) {
          window.clearInterval(demoTimer);
          demoTimer = null;
          demoBtn.textContent = "▶ Проиграть тест-перебор";
          return;
        }
        // Simple minor arpeggio inside F#3..F#5 (A3, C4, E4, A4, E4, C4, G3, B3, D4, G4, D4, B3, F#3)
        const pattern = [3, 6, 10, 15, 10, 6, 1, 5, 8, 13, 8, 5, 0];
        let idx = 0;
        demoBtn.textContent = "■ Остановить";
        playNote(pattern[idx++], { highlightMs: 260 });
        demoTimer = window.setInterval(function () {
          if (idx >= pattern.length) {
            window.clearInterval(demoTimer);
            demoTimer = null;
            demoBtn.textContent = "▶ Проиграть тест-перебор";
            return;
          }
          playNote(pattern[idx++], { highlightMs: 260 });
        }, 210);
      });
    }
  }

  function bindTabGroups() {
    // Installation tabs
    const installBtns = document.querySelectorAll("[data-install-tab]");
    const installPanels = document.querySelectorAll("[data-install-panel]");
    installBtns.forEach(function (btn) {
      btn.addEventListener("click", function () {
        const key = btn.getAttribute("data-install-tab");
        installBtns.forEach(function (b) {
          b.classList.toggle("active", b === btn);
        });
        installPanels.forEach(function (p) {
          p.classList.toggle("active", p.getAttribute("data-install-panel") === key);
        });
      });
    });

    // Converter mode tabs
    const convBtns = document.querySelectorAll("[data-conv-tab]");
    const convPanels = document.querySelectorAll("[data-conv-panel]");
    convBtns.forEach(function (btn) {
      btn.addEventListener("click", function () {
        const key = btn.getAttribute("data-conv-tab");
        convBtns.forEach(function (b) {
          b.classList.toggle("active", b === btn);
        });
        convPanels.forEach(function (p) {
          p.classList.toggle("active", p.getAttribute("data-conv-panel") === key);
        });
      });
    });
  }

  function bindCopyButtons() {
    document.querySelectorAll(".copy-btn").forEach(function (btn) {
      btn.addEventListener("click", function () {
        const text = btn.getAttribute("data-copy");
        if (!text) return;

        function markCopied() {
          const orig = btn.textContent;
          btn.textContent = "OK";
          btn.classList.add("copied");
          window.setTimeout(function () {
            btn.textContent = orig;
            btn.classList.remove("copied");
          }, 1200);
        }

        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(text).then(markCopied).catch(function () {
            fallbackCopy(text, markCopied);
          });
        } else {
          fallbackCopy(text, markCopied);
        }
      });
    });
  }

  function fallbackCopy(text, onDone) {
    const ta = document.createElement("textarea");
    ta.value = text;
    ta.style.position = "fixed";
    ta.style.opacity = "0";
    document.body.appendChild(ta);
    ta.select();
    try {
      document.execCommand("copy");
      onDone();
    } catch (_e) {
      // Ignore if clipboard is blocked
    }
    document.body.removeChild(ta);
  }

  buildKeyboard();
  updateInstInfo();
  bindInstrumentButtons();
  bindTabGroups();
  bindCopyButtons();
})();
