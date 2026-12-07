package dev.nosa.hex;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.*;
import android.os.SystemClock;
import android.view.View;

/**
 * Hardware-accelerated Android Canvas port of Hex's MIT-licensed dot_scope simulation. 43 × 9
 * phosphor dots, two independent voice-driven braided traces with two-stage phosphor decay,
 * analytical spring morphs, enter scanner, Flow processing wave, Done center-out wipe, and coral
 * failure pulse. See THIRD_PARTY_NOTICES.md for upstream attribution.
 */
public final class DotScopeView extends View {
  private static final int COLS = 43;
  private static final int ROWS = 9;
  private static final int DOTS = COLS * ROWS;
  private static final int SUB = 2;
  private static final int SAMPLES = (COLS - 1) * SUB + 1;
  private static final int HISTORY = 512;
  private static final float STEP = 1f / 240f;
  private static final float TAU = (float) (2.0 * Math.PI);
  private static final float PITCH = 2.6f;
  private static final float HEIGHT = 26f;
  private static final float HALF_H = HEIGHT * 0.5f;

  private static final float IDLE_WIDTH = 32f;
  private static final float STARTING_WIDTH = 48f;
  private static final float RECORDING_WIDTH = 112f;
  private static final float PROCESSING_WIDTH = 76f;

  private static final float ENTER_DURATION = 0.42f;
  private static final float WIPE_DURATION = 0.30f;
  private static final float FAIL_DURATION = 0.38f;
  private static final float PHOSPHOR_HEAD = 0.15f;
  private static final float PHOSPHOR_TAIL = 0.60f;
  private static final float BREATH_PERIOD = 5.5f;
  private static final float WORK_HELIX = 2.6f;
  private static final float FLOW_SPACING = 0.7f;
  private static final float SHIMMER_PASS = 0.55f;
  private static final float CARRIER_REST = 0.14f;
  private static final float HELIX_CYCLES = 1.6f;
  private static final float HISTORY_SPEED = 150f;
  private static final float TRANSITION_DURATION = 0.30f;
  private static final float TRANSITION_BOUNCE = 0.15f;

  private static final float[] SPEEDS = {0.8f, 1.25f, 1.85f, 2.6f};
  private static final float[] BASE = {0.55f, 0.42f, 0.3f, 0.2f};
  private static final float[] SPATIAL = {1.4f, 2.4f, 3.8f, 5.6f};

  /** Analytical damped harmonic oscillator matching Hex's spring.rs. */
  private static final class Spring {
    float x, v, target;

    Spring(float initial) {
      this.x = initial;
      this.target = initial;
    }

    void jump(float value) {
      x = value;
      target = value;
      v = 0;
    }

    void stepTo(float nextTarget, float duration, float bounce, float dt) {
      target = nextTarget;
      if (dt <= 0) return;
      float omega = TAU / Math.max(0.01f, duration);
      float zeta = bounce >= 0 ? Math.max(0f, 1f - bounce) : 1f / Math.max(0.01f, 1f + bounce);
      float x0 = x - target;
      float v0 = v;
      if (zeta < 0.9999f) {
        float decay = zeta * omega;
        float omegaD = omega * (float) Math.sqrt(1f - zeta * zeta);
        float exp = (float) Math.exp(-decay * dt);
        float sin = (float) Math.sin(omegaD * dt);
        float cos = (float) Math.cos(omegaD * dt);
        float sinOverD = sin / omegaD;
        x = target + exp * (x0 * (cos + decay * sinOverD) + v0 * sinOverD);
        v = exp * (-x0 * omega * omega * sinOverD + v0 * (cos - decay * sinOverD));
      } else {
        float exp = (float) Math.exp(-omega * dt);
        x = target + exp * (x0 + (v0 + omega * x0) * dt);
        v = exp * (v0 - omega * (v0 + omega * x0) * dt);
      }
    }

    boolean settled() {
      return Math.abs(x - target) < 0.03f && Math.abs(v) < 0.2f;
    }
  }

  /** Voice envelope, energy reservoir, and syllable kick matching Hex's scope.rs. */
  private static final class Voice {
    float level, reservoir, energy, kick, kickVel, band;

    void step(float raw, float h) {
      float prev = level;
      float tau = raw > level ? 0.035f : 0.095f;
      level += (raw - level) * (1f - (float) Math.exp(-h / tau));
      float rise = Math.max(0f, (level - prev) / h);
      reservoir += (1.75f * level * level - reservoir / 1.8f) * h;
      energy = 1f - (float) Math.exp(-reservoir * 1.45f);
      float w = TAU * 1.3f, z = 0.22f;
      kickVel += (-w * w * kick - 2f * z * w * kickVel + 15f * rise + 2.2f * level) * h;
      kick += kickVel * h;
      float bandTau = raw > band ? 0.025f : 0.14f;
      band += (raw - band) * (1f - (float) Math.exp(-h / bandTau));
    }

    void reset() {
      level = reservoir = energy = kick = kickVel = band = 0;
    }
  }

  /** One braided oscilloscope trace with 5-channel delay line and glow spring. */
  private static final class Trace {
    float envelope, amplitude, ampVel;
    float glowFast, glowSpring, glowSpringVel, glowSlow, glow;
    final float[] phases;
    final float[] history = new float[HISTORY * 5];
    int head;

    Trace(float[] initialPhases) {
      this.phases = initialPhases.clone();
    }

    void tick(Voice voice, float live, float speed, float h) {
      envelope += (voice.level - envelope) * (1f - (float) Math.exp(-h / (voice.level > envelope ? 0.022f : 0.15f)));
      float w = TAU * 6.5f;
      ampVel += (-w * w * (amplitude - envelope) - 2f * 0.52f * w * ampVel) * h;
      amplitude += ampVel * h;
      glowFast += (voice.level - glowFast) * (1f - (float) Math.exp(-h / (voice.level > glowFast ? 0.045f : 0.13f)));
      float gw = TAU * 3.6f;
      glowSpringVel += (-gw * gw * (glowSpring - glowFast) - 2f * 0.5f * gw * glowSpringVel) * h;
      glowSpring += glowSpringVel * h;
      glowSlow += (voice.level - glowSlow) * (1f - (float) Math.exp(-h / (voice.level > glowSlow ? 0.15f : 0.7f)));
      float swell = 0.8f * Math.max(0f, glowSpring - 0.25f) + 0.04f * Math.max(-0.5f, voice.kick);
      glow = Math.min(1.15f, Math.max(0f, swell) + 0.42f * glowSlow + 0.2f * voice.energy) * live;

      float go = 0.6f + 1.1f * Math.min(1f, envelope * 1.6f);
      for (int c = 0; c < 4; c++) {
        phases[c] = (phases[c] + h * TAU * SPEEDS[c] * go * speed) % TAU;
      }
      float emphasis = 0.35f + 0.65f * Math.min(2f, voice.band / (voice.band + 0.06f));
      int offset = head * 5;
      float amp = Math.max(0f, amplitude) * live;
      history[offset] = amp;
      for (int c = 0; c < 4; c++) {
        history[offset + 1 + c] = amp * BASE[c] * emphasis;
      }
      head = (head + 1) % HISTORY;
    }

    float past(float delay, int channel) {
      float d = Math.min(HISTORY - 2, delay / STEP);
      int i = (int) d;
      float k = d - i;
      int a = (head + 2 * HISTORY - 1 - i) % HISTORY;
      int b = (a + HISTORY - 1) % HISTORY;
      return history[a * 5 + channel] * (1f - k) + history[b * 5 + channel] * k;
    }

    void clearHistory() {
      envelope = amplitude = ampVel = glowFast = glowSpring = glowSpringVel = glowSlow = glow = 0;
      java.util.Arrays.fill(history, 0f);
    }
  }

  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Voice[] voices = {new Voice(), new Voice()};
  private final Trace[] traces = {
    new Trace(new float[] {0.1f, 1.7f, 3.3f, 4.6f}),
    new Trace(new float[] {2.4f, 0.6f, 5.1f, 1.9f}),
  };
  private final float[][] headPhosphor = {new float[DOTS], new float[DOTS]};
  private final float[][] tailPhosphor = {new float[DOTS], new float[DOTS]};
  private final float[] dotPower = new float[DOTS];
  private final float[] dotFresh = new float[DOTS];
  private final float[][] ys = {new float[SAMPLES], new float[SAMPLES]};
  private final float[][] brights = {new float[SAMPLES], new float[SAMPLES]};

  private final Spring widthSpring = new Spring(IDLE_WIDTH);
  private final Spring scaleSpring = new Spring(1f);
  private final Spring coolSpring = new Spring(0f);
  private final Spring failSpring = new Spring(0f);
  private final Spring scopeSpring = new Spring(0f);

  private float input;
  private float live;
  private float carrier;
  private float flowOffset;
  private float flowTurn;
  private float grid;
  private float time;
  private float elapsed;
  private float pending;
  private float speedAtDone;
  private long steps;
  private long last;
  private float appearanceScale = 1f;
  private String state = "idle";
  private boolean recoverable;

  private final RectF plate = new RectF();
  private final RectF shadowRect = new RectF();
  private final RectF glowRect = new RectF();
  private final Path hex = new Path();
  private final Path clip = new Path();

  public DotScopeView(Context c) {
    super(c);
    setFocusable(false);
    setClickable(true);
  }

  /** Hex's synthetic voice phrase generator for AppearanceActivity previews. */
  static float demoLevel(float tSec) {
    float phraseLen = 2.4f;
    float spoken = 1.7f;
    float phrase = (float) Math.floor(tSec / phraseLen);
    float t = tSec - phrase * phraseLen;
    if (t > spoken) return 0.04f;
    float shape = (float) Math.pow(Math.sin(Math.PI * t / spoken), 0.4);
    float rate = TAU * (4.3f + 0.6f * (float) Math.sin(phrase * 1.7f));
    float syllable = 0.5f + 0.5f * (float) Math.sin(rate * t + phrase);
    float stress = 0.75f + 0.25f * (float) Math.sin(TAU * 1.1f * t + 2f * phrase);
    return Math.max(0f, Math.min(1f, 0.08f + 0.82f * shape * (float) Math.pow(syllable, 1.6) * stress));
  }

  @Override
  public boolean performClick() {
    super.performClick();
    return true;
  }

  void recoverable(boolean value) {
    if (recoverable == value) return;
    recoverable = value;
    invalidate();
  }

  void level(float normalized) {
    input = Math.max(0f, Math.min(1f, normalized));
  }

  void appearance(float scale, float opacity) {
    appearanceScale = scale;
    setAlpha(opacity);
    invalidate();
  }

  void state(String next) {
    if (next.equals(state)) return;
    String prev = state;
    state = next;
    elapsed = 0f;
    if (next.equals("starting")) {
      clearDots();
      scaleSpring.v += 1.6f; // Crisp tactile tap impulse.
    } else if (next.equals("recording")) {
      if (prev.equals("idle") || prev.equals("done") || prev.equals("failed")) {
        clearDots();
      }
      scaleSpring.v += 1.2f;
    } else if (next.equals("processing")) {
      flowOffset = -widthSpring.x * 0.5f - 4f;
    } else if (next.equals("done")) {
      float workPeriod = 2f * SHIMMER_PASS;
      float pulseSpeed = (PROCESSING_WIDTH * 0.5f + 12f) / (1.4f * workPeriod);
      speedAtDone = 1.5f * pulseSpeed;
    } else if (next.equals("failed")) {
      scaleSpring.v -= 1.4f;
    }
    last = SystemClock.elapsedRealtimeNanos();
    invalidate();
  }

  private void clearDots() {
    java.util.Arrays.fill(headPhosphor[0], 0f);
    java.util.Arrays.fill(headPhosphor[1], 0f);
    java.util.Arrays.fill(tailPhosphor[0], 0f);
    java.util.Arrays.fill(tailPhosphor[1], 0f);
    java.util.Arrays.fill(dotPower, 0f);
    java.util.Arrays.fill(dotFresh, 0f);
    voices[0].reset();
    voices[1].reset();
    traces[0].clearHistory();
    traces[1].clearHistory();
  }

  private static float smoothstep(float a, float b, float x) {
    float t = Math.max(0f, Math.min(1f, (x - a) / (b - a)));
    return t * t * (3f - 2f * t);
  }

  private static float bump(float d, float w) {
    float q = d / w;
    return (float) Math.exp(-q * q);
  }

  private static float passPosition(float p) {
    float c = Math.max(0f, Math.min(1f, p));
    return 0.5f - 0.5f * (float) Math.cos(Math.PI * c);
  }

  private static float hermite(float start, float speed, float end, float t) {
    float c = Math.max(0f, Math.min(1f, t));
    float t2 = c * c, t3 = t2 * c;
    return (2f * t3 - 3f * t2 + 1f) * start
        + (t3 - 2f * t2 + c) * WIPE_DURATION * speed
        + (3f * t2 - 2f * t3) * end;
  }

  private static float roundedBoxSdf(float px, float py, float hx, float hy, float r) {
    float qx = Math.abs(px) - hx + r;
    float qy = Math.abs(py) - hy + r;
    float ox = Math.max(qx, 0f), oy = Math.max(qy, 0f);
    return (float) Math.hypot(ox, oy) + Math.min(Math.max(qx, qy), 0f) - r;
  }

  private void stepSimulation(boolean reduce) {
    float h = STEP;
    boolean recording = state.equals("recording");
    boolean starting = state.equals("starting");
    boolean processing = state.equals("processing");
    boolean done = state.equals("done");
    boolean failed = state.equals("failed");

    if (done && elapsed >= WIPE_DURATION + 0.08f) {
      state = "idle";
      elapsed = 0f;
      done = false;
    } else if (failed && elapsed >= FAIL_DURATION) {
      state = "idle";
      elapsed = 0f;
      failed = false;
    }

    float level = recording ? input : starting ? 0.12f : 0f;
    voices[0].step(level, h);
    voices[1].step(level * 0.85f, h);
    float liveTarget = (recording || starting) ? 1f : 0f;
    live += (liveTarget - live) * (1f - (float) Math.exp(-h / 0.55f));

    float speed = reduce ? 0f : 1f;
    traces[0].tick(voices[0], live, speed, h);
    traces[1].tick(voices[1], live, speed, h);

    float energy = Math.max(voices[0].energy, voices[1].energy);
    boolean working = processing || done;
    flowTurn += ((working ? 1f : 0f) - flowTurn) * (1f - (float) Math.exp(-h / 0.25f));
    float workPeriod = 2f * SHIMMER_PASS;
    float flowSpacing = FLOW_SPACING * PROCESSING_WIDTH;
    float flowSpeed = flowSpacing / workPeriod;
    if (working) {
      flowOffset += flowSpeed * h;
    }
    float restTurn = CARRIER_REST + 0.22f * energy;
    float flowTurnHz = flowSpeed * HELIX_CYCLES / Math.max(1f, widthSpring.x);
    float turn = restTurn + (flowTurnHz - restTurn) * flowTurn;
    carrier = (carrier + h * TAU * turn * speed) % TAU;

    float targetWidth =
        recording
            ? RECORDING_WIDTH
            : processing
                ? PROCESSING_WIDTH
                : starting
                    ? STARTING_WIDTH
                    : done
                        ? (elapsed < 0.16f ? PROCESSING_WIDTH : IDLE_WIDTH)
                        : failed
                            ? (elapsed < 0.18f ? Math.max(48f, widthSpring.target) : IDLE_WIDTH)
                            : IDLE_WIDTH;
    float targetCool = (processing || done) ? 1f : 0f;
    float targetFail = failed ? 1f : 0f;
    float targetScope = (recording || starting || processing || done || failed) ? 1f : 0f;
    float targetScale = starting ? 1.04f : 1f;

    if (reduce) {
      widthSpring.jump(targetWidth);
      scaleSpring.jump(1f);
      coolSpring.stepTo(targetCool, 0.16f, 0f, h);
      failSpring.stepTo(targetFail, 0.16f, 0f, h);
      scopeSpring.stepTo(targetScope, 0.16f, 0f, h);
    } else {
      widthSpring.stepTo(targetWidth, TRANSITION_DURATION, TRANSITION_BOUNCE, h);
      scaleSpring.stepTo(targetScale, 0.24f, 0.22f, h);
      coolSpring.stepTo(targetCool, TRANSITION_DURATION, 0f, h);
      failSpring.stepTo(targetFail, 0.22f, 0f, h);
      scopeSpring.stepTo(targetScope, 0.22f, 0f, h);
    }

    elapsed += h;
    if (!reduce) time += h;
    steps++;
    if ((steps & 1L) == 0 && (scopeSpring.x > 0.01f || targetScope > 0f)) {
      beam(2f * h, reduce);
    }
  }

  private void beam(float hb, boolean reduce) {
    float width = Math.max(HEIGHT, widthSpring.x);
    float halfW = width * 0.5f;
    float mid = (ROWS - 1) * 0.5f;
    float halfY = mid - 0.55f;
    float breath = reduce ? 0.5f : 0.5f + 0.5f * (float) Math.sin(time * TAU / BREATH_PERIOD);

    // Compute scan envelope matching Hex's Scope::scan.
    float scanHelix = 1f;
    float scanDecay = 1f;
    float scanTail = 1f;
    float e = elapsed;
    int mode = 0; // 0=enter/rec, 1=flow work, 2=done clear, 3=still/fail
    float p1 = 1e4f, p2 = 0f, p3 = 1f, p4 = 0f;
    float flowSpacing = FLOW_SPACING * PROCESSING_WIDTH;

    if (reduce || state.equals("failed") || state.equals("idle")) {
      mode = 3;
      grid = state.equals("idle") ? Math.max(0f, grid - hb * 4f) : 1f;
    } else if (state.equals("starting")) {
      mode = 0;
      p1 = (halfW + 8f) * passPosition(e / 0.26f);
      p2 = 2.2f * (1f - smoothstep(0.06f, 0.26f, e));
      p3 = smoothstep(0f, 0.08f, e);
      grid = Math.min(1f, e / 0.22f);
    } else if (state.equals("recording")) {
      mode = 0;
      p1 = (halfW + 12f) * passPosition(e / ENTER_DURATION);
      p2 = 2.8f * (1f - smoothstep(0.08f, ENTER_DURATION, e));
      p3 = smoothstep(0f, 0.1f, e);
      grid = Math.min(1f, e / 0.3f);
    } else if (state.equals("processing")) {
      mode = 1;
      float enter = smoothstep(0f, 0.35f, e);
      scanHelix = 1f + (WORK_HELIX - 1f) * enter;
      p1 = 2.5f * smoothstep(0.05f, 0.3f, e); // head
      p2 = 0.9f * enter; // swell
      grid = 1f;
    } else if (state.equals("done")) {
      mode = 2;
      scanHelix = WORK_HELIX;
      scanDecay = 1f - 0.6f * smoothstep(0f, 0.12f, e);
      scanTail = 1f - smoothstep(0f, 0.15f, e);
      grid = 1f - smoothstep(0.2f, 0.4f, e);
      p1 = hermite(0f, speedAtDone, halfW + 8f, e / WIPE_DURATION); // front
      p2 = 2.8f * smoothstep(0f, 0.04f, e) * (1f - smoothstep(0.22f, 0.32f, e)); // head
      p3 = 2.5f * (1f - smoothstep(0f, 0.18f, e)); // glow
      p4 = 0.9f; // swell
    }

    float rest = (0.55f + 0.35f * breath) * (0.4f + 0.6f * live) * scanHelix;
    float colMid = (COLS - 1) * 0.5f;

    for (int k = 0; k < 2; k++) {
      Trace trace = traces[k];
      float sign = k == 0 ? 1f : -1f;
      float[] yArr = ys[k];
      float[] bArr = brights[k];
      for (int s = 0; s < SAMPLES; s++) {
        float x = (s / (float) SUB - colMid) * PITCH;
        float own = Math.abs(x);
        if (own > halfW) {
          yArr[s] = mid;
          bArr[s] = 0f;
          continue;
        }
        float ampEnv, brightEnv, swellEnv;
        if (mode == 0) {
          float drawn = p3 * (1f - smoothstep(Math.max(0f, p1 - 14f), Math.max(0.001f, p1), own));
          ampEnv = drawn * (1f - smoothstep(Math.max(0f, p1 - 22f), Math.max(0.001f, p1 - 3f), own));
          float beam = p2 * bump(own - p1, 6f);
          brightEnv = ampEnv + beam;
          swellEnv = 1.8f * p3 * (p2 / 2.8f) * bump(own - Math.max(0f, p1 - 14f), 14f);
        } else if (mode == 1) {
          float fl = flowLight(x, flowOffset, flowSpacing);
          ampEnv = 1f;
          brightEnv = 1f + p1 * fl;
          swellEnv = p2 * fl;
        } else if (mode == 2) {
          float keep = smoothstep(p1 - 12f, p1 - 2f, own);
          float fl = flowLight(x, flowOffset, flowSpacing);
          ampEnv = keep;
          brightEnv = keep * (1f + p3 * fl) + p2 * bump(own - p1, 6f);
          swellEnv = keep * p4 * fl;
        } else {
          ampEnv = 1f;
          brightEnv = 1f;
          swellEnv = 0f;
        }

        float xn = (x + halfW) / width;
        float ends = Math.min(smoothstep(-halfW + 3f, -halfW + 17f, x), smoothstep(-halfW + 3f, -halfW + 17f, -x));
        float reach = 1f - 0.8f * smoothstep(14f, Math.max(15f, halfW), own);
        float delay = own / HISTORY_SPEED;
        float a = trace.past(delay, 0);
        float spread = 0f;
        for (int c = 0; c < 4; c++) {
          spread += trace.past(delay, 1 + c) * (float) Math.sin(TAU * SPATIAL[c] * xn - trace.phases[c]);
        }
        float helix = (rest + swellEnv + halfY * 0.55f * a * reach)
            * (float) Math.sin(TAU * HELIX_CYCLES * xn - carrier);
        float y = halfY * (float) Math.tanh((helix + halfY * 0.7f * spread * reach) / halfY) * ends * ampEnv;
        yArr[s] = mid - sign * y;
        float spatialBright = (0.3f + 0.7f * Math.min(1f, a * 1.8f)) * (0.45f + 0.55f * ends);
        bArr[s] = spatialBright * ampEnv + 0.36f * Math.max(0f, brightEnv - ampEnv);
      }
      for (int s = 0; s < SAMPLES; s++) {
        float slope = (yArr[Math.min(SAMPLES - 1, s + 1)] - yArr[Math.max(0, s - 1)]) * SUB * 0.5f;
        bArr[s] *= 0.45f + 0.55f / (float) Math.sqrt(1f + 0.22f * slope * slope);
      }
    }

    float headKeep = (float) Math.exp(-hb / Math.max(0.01f, PHOSPHOR_HEAD * scanDecay));
    float tailKeep = (float) Math.exp(-hb / Math.max(0.01f, PHOSPHOR_TAIL * scanDecay));
    float dx = 1f / SUB;
    float dx2 = dx * dx;

    for (int col = 0; col < COLS; col++) {
      float cx = (col - colMid) * PITCH;
      if (Math.abs(cx) > halfW + 2f) continue;
      int s0 = Math.max(0, (col - 2) * SUB);
      int s1 = Math.min(SAMPLES - 1, (col + 2) * SUB);
      for (int row = 0; row < ROWS; row++) {
        int n = row * COLS + col;
        float now = 0f, total = 0f;
        float lit0 = 0f, lit1 = 0f;
        for (int k = 0; k < 2; k++) {
          float[] yArr = ys[k];
          float best = Float.MAX_VALUE;
          int nearest = col * SUB;
          for (int s = s0; s < s1; s++) {
            float ay = yArr[s];
            float dy = yArr[s + 1] - ay;
            float px = col - s * dx;
            float py = row - ay;
            float t = Math.max(0f, Math.min(1f, (px * dx + py * dy) / (dx2 + dy * dy)));
            float ex = px - t * dx;
            float ey = py - t * dy;
            float d2 = ex * ex + ey * ey;
            if (d2 < best) {
              best = d2;
              nearest = s;
            }
          }
          float br = brights[k][nearest];
          float onBeam = (float) Math.exp(-best / 0.25f);
          float instant = Math.min(1.2f, onBeam + 0.5f * (float) Math.exp(-Math.sqrt(best) / 0.8f)) * br;
          float core = onBeam * br;
          float hd = Math.max(headPhosphor[k][n] * headKeep, core);
          headPhosphor[k][n] = hd;
          float tl = Math.max(tailPhosphor[k][n] * tailKeep, core);
          tailPhosphor[k][n] = tl;
          float light = Math.max(instant, Math.max(hd, 0.55f * scanTail * tl));
          if (k == 0) lit0 = light;
          else lit1 = light;
          now += instant;
          total += light;
        }
        float power = 1f - (1f - Math.min(1f, lit0)) * (1f - Math.min(1f, lit1));
        dotPower[n] = Math.max(0f, Math.min(1f, power));
        dotFresh[n] = Math.min(1f, now / Math.max(1e-4f, total));
      }
    }
  }

  private static float flowLight(float x, float offset, float spacing) {
    float rem = ((x - offset + spacing * 0.5f) % spacing + spacing) % spacing;
    float d = rem - spacing * 0.5f;
    return bump(d, 7f);
  }

  private static float mix(float a, float b, float t) {
    return a + (b - a) * t;
  }

  @Override
  protected void onDraw(Canvas canvas) {
    super.onDraw(canvas);
    long now = SystemClock.elapsedRealtimeNanos();
    float dt = last == 0 ? 1f / 60f : Math.min(0.05f, (now - last) / 1e9f);
    last = now;
    boolean reduce = !ValueAnimator.areAnimatorsEnabled();

    pending += dt;
    while (pending >= STEP) {
      pending -= STEP;
      stepSimulation(reduce);
    }

    float width = Math.max(HEIGHT, widthSpring.x);
    float half = width * 0.5f;
    float cool = Math.max(0f, Math.min(1f, coolSpring.x));
    float fail = Math.max(0f, Math.min(1f, failSpring.x));
    float scopeMix = Math.max(0f, Math.min(1f, scopeSpring.x));
    float hexMix = 1f - scopeMix;
    float voiceGlow = (traces[0].glow + traces[1].glow) * 0.5f;

    // Exact dark-theme Hex palette (warm pearl -> agent blue -> coral failure).
    float baseR = mix(mix(0.86f, 0.70f, cool), 1.00f, fail);
    float baseG = mix(mix(0.83f, 0.78f, cool), 0.38f, fail);
    float baseB = mix(mix(0.77f, 0.90f, cool), 0.31f, fail);
    float coreR = mix(mix(0.98f, 0.92f, cool), 1.00f, fail);
    float coreG = mix(mix(0.96f, 0.95f, cool), 0.66f, fail);
    float coreB = mix(mix(0.92f, 1.00f, cool), 0.60f, fail);

    float density = getResources().getDisplayMetrics().density;
    float scale = density * 1.25f * appearanceScale * Math.max(0.7f, scaleSpring.x);

    canvas.save();
    canvas.translate(getWidth() * 0.5f, getHeight() * 0.5f);
    canvas.scale(scale, scale);

    // Hardware-accelerated soft layered drop shadow (replaces CPU setShadowLayer).
    paint.setStyle(Paint.Style.FILL);
    shadowRect.set(-half - 2.2f, -HALF_H + 1.0f, half + 2.2f, HALF_H + 5.2f);
    paint.setColor(0x1f000000);
    canvas.drawRoundRect(shadowRect, HALF_H + 2.2f, HALF_H + 2.2f, paint);
    shadowRect.set(-half - 0.8f, -HALF_H + 1.0f, half + 0.8f, HALF_H + 3.2f);
    paint.setColor(0x36000000);
    canvas.drawRoundRect(shadowRect, HALF_H + 0.8f, HALF_H + 0.8f, paint);

    // Pill plate + crisp rim.
    plate.set(-half, -HALF_H, half, HALF_H);
    paint.setColor(0xf0111114);
    canvas.drawRoundRect(plate, HALF_H, HALF_H, paint);

    paint.setStyle(Paint.Style.STROKE);
    paint.setStrokeWidth(0.65f);
    int rimR = (int) (mix(255f, baseR * 255f, Math.max(cool, fail) * 0.65f));
    int rimG = (int) (mix(255f, baseG * 255f, Math.max(cool, fail) * 0.65f));
    int rimB = (int) (mix(255f, baseB * 255f, Math.max(cool, fail) * 0.65f));
    int rimA = (int) (34 + 34 * Math.max(cool, fail) + 18 * Math.min(1f, voiceGlow));
    paint.setColor(Color.argb(Math.min(255, rimA), rimR, rimG, rimB));
    canvas.drawRoundRect(plate, HALF_H, HALF_H, paint);
    paint.setStyle(Paint.Style.FILL);

    // Phosphor dot-scope field (smoothly crossfaded with idle hexagon).
    if (scopeMix > 0.01f) {
      canvas.save();
      clip.reset();
      clip.addRoundRect(plate, HALF_H, HALF_H, Path.Direction.CW);
      canvas.clipPath(clip);

      // Ambient central voice glow matching rune_hud.wgsl.
      if (voiceGlow > 0.01f) {
        float reach = 34f + 20f * voiceGlow;
        float strength = 0.165f * Math.min(1f, voiceGlow) * scopeMix;
        int gr = (int) (mix(baseR, coreR, 0.45f) * 255f);
        int gg = (int) (mix(baseG, coreG, 0.45f) * 255f);
        int gb = (int) (mix(baseB, coreB, 0.45f) * 255f);
        for (int ring = 0; ring < 3; ring++) {
          float frac = 1f - ring * 0.3f;
          float rx = reach * frac;
          float ry = HALF_H * (1.25f - ring * 0.2f);
          glowRect.set(-rx, -ry, rx, ry);
          paint.setColor(Color.argb((int) (strength * (0.42f + 0.25f * ring) * 255f), gr, gg, gb));
          canvas.drawOval(glowRect, paint);
        }
      }

      float colMid = (COLS - 1) * 0.5f;
      float rowMid = (ROWS - 1) * 0.5f;
      float presence = 0.5f + 0.5f * Math.max(live, cool);
      for (int col = 0; col < COLS; col++) {
        float x = (col - colMid) * PITCH;
        if (Math.abs(x) > half - 1.2f) continue;
        for (int row = 0; row < ROWS; row++) {
          float y = (row - rowMid) * PITCH;
          float cap = -roundedBoxSdf(x, y, half, HALF_H, HALF_H);
          float mask = smoothstep(1.4f, 4.6f, cap);
          if (mask <= 0f) continue;

          int n = row * COLS + col;
          float power = Math.max(dotPower[n], 1e-5f);
          float fresh = dotFresh[n];
          float rowFrac = Math.abs(y) / HALF_H;
          float floorAlpha = 0.075f * (1f - 0.7f * smoothstep(0.35f, 0.95f, rowFrac)) * presence * grid;
          float curve = 0.9f * mix(1.4f, 1.0f, fresh);
          float alpha = (floorAlpha + (0.96f - floorAlpha) * (float) Math.pow(power, curve)) * mask * scopeMix;
          if (alpha < 0.01f) continue;

          float dotRadius = (0.25f + 0.17f * (float) Math.pow(power, 0.6f))
              * mix(1f, mix(0.82f, 1f, fresh), smoothstep(0.03f, 0.2f, power)) * PITCH;
          float core = Math.min(0.9f, power * power * 1.1f) * mix(0.3f, 1f, fresh);
          int r = (int) (mix(baseR, coreR, core) * 255f);
          int g = (int) (mix(baseG, coreG, core) * 255f);
          int b = (int) (mix(baseB, coreB, core) * 255f);

          if (power > 0.06f) {
            int bloomA = (int) (0.16f * power * power * mask * scopeMix * 255f);
            if (bloomA > 1) {
              paint.setColor(Color.argb(Math.min(255, bloomA), r, g, b));
              canvas.drawCircle(x, y, dotRadius * 2.05f, paint);
            }
          }
          paint.setColor(Color.argb(Math.min(255, (int) (alpha * 255f)), r, g, b));
          canvas.drawCircle(x, y, dotRadius, paint);
        }
      }
      canvas.restore();
    }

    // Hairline hexagon mark (smoothly crossfades + scales in when returning to idle).
    if (hexMix > 0.01f) {
      float hexScale = 0.78f + 0.22f * hexMix;
      hex.reset();
      for (int k = 0; k < 6; k++) {
        double a = Math.PI * k / 3.0 - Math.PI * 0.5;
        float hx = (float) Math.cos(a) * 6f * hexScale;
        float hy = (float) Math.sin(a) * 6f * hexScale;
        if (k == 0) hex.moveTo(hx, hy);
        else hex.lineTo(hx, hy);
      }
      hex.close();
      paint.setColor(Color.argb((int) (hexMix * 255f), 219, 212, 196));
      paint.setStyle(Paint.Style.STROKE);
      paint.setStrokeWidth(0.95f);
      canvas.drawPath(hex, paint);
      paint.setStyle(Paint.Style.FILL);
      if (recoverable) {
        paint.setColor(Color.argb((int) (hexMix * 255f), 223, 193, 139));
        canvas.drawCircle(10, -8, 2, paint);
      }
    }

    canvas.restore();

    boolean animating =
        !state.equals("idle")
            || !widthSpring.settled()
            || !scaleSpring.settled()
            || !coolSpring.settled()
            || !failSpring.settled()
            || !scopeSpring.settled();
    if (isAttachedToWindow() && animating) {
      postInvalidateOnAnimation();
    }
  }
}
