/*
 * PTubeMusic EJS glue v1 (GPL-3.0).
 * yt-dlp EJS(lib·core)를 올린 WebView 안에서 player.js 를 전처리하고, 그 player 의 n·서명 해법 함수를 붙잡아 둔다.
 * EJS 0.8.0 의 전역 jsc 와 다음 판에서 예상되는 jsc.default 를 모두 받는다.
 */
(function (g) {
  var jscFn = typeof g.jsc === 'function' ? g.jsc
    : (g.jsc && typeof g.jsc.default === 'function') ? g.jsc.default : null;
  var cur = { id: null, fns: null };

  // yt-dlp 는 EJS 를 Deno 에서 돌린다(document·navigator·XMLHttpRequest 가 없음). WebView 에는 진짜 브라우저 전역이
  // 있어 player 가 브라우저용 경로로 들어가 실패하므로(2026-11 player b485e332: addOnDisposeCallback), 그 이름들을
  // 가린 상자 안에서 실행한다. 준비 코드가 만드는 가짜 location 등도 진짜 페이지가 아니라 이 상자에 들어간다.
  var SHADOWED = { globalThis: 1, window: 1, self: 1, document: 1, navigator: 1, location: 1, XMLHttpRequest: 1 };

  function sandbox() {
    var store = Object.create(null);
    // 상자 안 코드가 바꿔 끼운 전역 Function 을 보지 않게 진짜를 준다
    store.Function = RealFunction;
    var box = new Proxy(store, {
      has: function (t, k) { return k in SHADOWED || k in store; },
      get: function (t, k) {
        if (k === Symbol.unscopables) return undefined;
        if (k === 'globalThis' || k === 'window' || k === 'self') return box;
        if (k in store) return store[k];
        if (k in SHADOWED) return undefined;
        var v = g[k];
        // setTimeout 같은 브라우저 함수는 this 가 진짜 전역이어야 한다(생성자는 그대로)
        return typeof v === 'function' && /^[a-z]/.test(String(k)) ? v.bind(g) : v;
      },
      set: function (t, k, v) { store[k] = v; return true; },
      defineProperty: function (t, k, d) { store[k] = d.value; return true; },
      deleteProperty: function (t, k) { delete store[k]; return true; }
    });
    return box;
  }

  var RealFunction = g.Function;

  function runSandboxed(code, result) {
    var box = sandbox();
    RealFunction('_result', '__ptubeBox', 'with (__ptubeBox) {\n' + code + '\n}').call(box, result, box);
  }

  // EJS core 는 전처리 직후 Function("_result", code)(obj) 로 player 를 한 번 실행한다 — 그 실행도 상자 안에서 하게
  // jsc 를 부르는 동안만 전역 Function 을 바꿔 끼운다(다른 용도의 호출은 그대로 넘긴다).
  function withSandboxedFunction(fn) {
    g.Function = function (a, b) {
      if (arguments.length === 2 && a === '_result') return function (r) { runSandboxed(b, r); };
      return RealFunction.apply(this, arguments);
    };
    try {
      return fn();
    } finally {
      g.Function = RealFunction;
    }
  }

  function prepare(id, preprocessed) {
    var fns = { n: null, sig: null };
    runSandboxed(preprocessed, fns);
    var has = { n: typeof fns.n === 'function', sig: typeof fns.sig === 'function' };
    if (!has.n && !has.sig) throw new Error('no solver functions');
    cur.id = id;
    cur.fns = fns;
    return has;
  }

  g.__ptubeEjs = {
    glue: 1,
    ok: !!jscFn,
    // 콜드: 원본 player → 전처리(무겁다) → 해법 함수. 전처리본은 앱이 디스크에 저장하도록 잠시 들고 있다.
    loadPlayer: function (id, source) {
      var out = withSandboxedFunction(function () {
        return jscFn({ type: 'player', player: source, requests: [], output_preprocessed: true });
      });
      if (!out || out.type !== 'result' || typeof out.preprocessed_player !== 'string') {
        throw new Error('preprocess failed: ' + (out && out.error));
      }
      var has = prepare(id, out.preprocessed_player);
      g.__pre = out.preprocessed_player;
      has.preLength = g.__pre.length;
      return has;
    },
    // 앱 재시작 등: 저장해 둔 전처리본으로 바로 해법 함수를 만든다(가볍다)
    loadPreprocessed: function (id, preprocessed) {
      return prepare(id, preprocessed);
    },
    // 서로게이트 쌍을 가르지 않도록 끝을 맞춰 조각을 돌려준다
    readPreprocessed: function (start, maxChars) {
      var p = g.__pre, end = Math.min(p.length, start + maxChars);
      if (end < p.length) {
        var c = p.charCodeAt(end - 1);
        if (c >= 0xD800 && c <= 0xDBFF) end--;
      }
      return p.substring(start, end);
    },
    dropPreprocessed: function () {
      g.__pre = null;
      return 0;
    },
    solve: function (id, type, challenges) {
      if (cur.id !== id || !cur.fns) throw new Error('player not loaded: ' + id);
      var f = cur.fns[type];
      if (typeof f !== 'function') throw new Error('Failed to extract ' + type + ' function');
      var out = {};
      for (var i = 0; i < challenges.length; i++) out[challenges[i]] = String(f(challenges[i]));
      return out;
    }
  };
})(globalThis);
