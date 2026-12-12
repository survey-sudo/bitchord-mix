// BitChord E0 host CLI: loopmix_queue
// Renders a multi-track continuous queue on one persistent ContinuousEngine
// (one clock, mmap tapes, one persistent vc108 limiter), exporting:
//   - continuous 48 kHz stereo PCM16 WAV (--out)
//   - structured engine events JSON (--events)
//   - join discontinuity report CSV (--joins-csv)
//   - optional bit-exact pre-limiter solo check (--solo-check)
//
// Build on dvb arena:
//   g++ -std=c++20 -O2 -I native -I native/third_party \
//       native/loopmix/loop_mix_renderer.cpp \
//       native/loopmix/continuous_engine.cpp \
//       native/loopmix/loop_mix_queue_main.cpp \
//       -o /tmp/loopmix_queue
//
// Copyright (C) 2026 Kushagra Singh. GPL-3.0-or-later, with the rest of BitChord.

#include "loopmix/continuous_engine.h"
#include "loopmix/loop_mix_renderer.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iostream>
#include <limits>
#include <memory>
#include <string>
#include <vector>

namespace {

using bitchord::loopmix::ContinuousEngine;
using bitchord::loopmix::EngineEvent;
using bitchord::loopmix::PreparedScript;
using bitchord::loopmix::Renderer;
using bitchord::loopmix::TapeSource;

// Reuse existing canonical JSON parser and script validators from loop_mix_host_script.h
// and installCanonicalFx from loop_mix_host_render.h.
bool writeStereoPcm16Wav(const std::string& path, int sr, const float* interleaved, int64_t frames) {
  std::ofstream out(path, std::ios::binary);
  if (!out) return false;
  const uint32_t dataBytes = static_cast<uint32_t>(frames * 4);
  const uint32_t riffSize = 36u + dataBytes;
  auto u32 = [&](uint32_t v) { out.write(reinterpret_cast<const char*>(&v), 4); };
  auto u16 = [&](uint16_t v) { out.write(reinterpret_cast<const char*>(&v), 2); };
  out.write("RIFF", 4); u32(riffSize); out.write("WAVE", 4);
  out.write("fmt ", 4); u32(16); u16(1); u16(2); u32(uint32_t(sr)); u32(uint32_t(sr) * 4); u16(4); u16(16);
  out.write("data", 4); u32(dataBytes);
  std::vector<int16_t> buf(8192);
  int64_t pos = 0;
  while (pos < frames * 2) {
    const int64_t n = std::min<int64_t>(int64_t(buf.size()), frames * 2 - pos);
    for (int64_t i = 0; i < n; ++i) {
      const float s = std::clamp(interleaved[pos + i], -1.0f, 1.0f);
      buf[static_cast<size_t>(i)] = static_cast<int16_t>(std::lrintf(s * 32767.0f));
    }
    out.write(reinterpret_cast<const char*>(buf.data()), static_cast<std::streamsize>(n * 2));
    pos += n;
  }
  return out.good();
}

uint16_t readU16(const uint8_t* p) { return uint16_t(p[0]) | (uint16_t(p[1]) << 8); }
uint32_t readU32(const uint8_t* p) {
  return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
}
bool readWavAtRate(const std::string&, std::vector<float>&, std::vector<float>&, int, std::string& err) {
  err = "wav_unused_in_queue_cli";
  return false;
}
bool writeWavStereo16(const std::string& path, const std::vector<float>& samples, size_t frames, int sr, std::string& err) {
  if (!writeStereoPcm16Wav(path, sr, samples.data(), int64_t(frames))) { err = "write_failed"; return false; }
  return true;
}

#include "loopmix/loop_mix_host_script.h"
#include "loopmix/loop_mix_host_render.h"

using render_script::JsonParser;
using render_script::JsonVal;

bool deckUsesStretch(const render_script::CanonicalDeckSetup& setup) {
  if (setup.knotFrames.size() < 2) return false;
  for (size_t i = 1; i < setup.knotFrames.size(); ++i) {
    const double df = setup.knotFrames[i] - setup.knotFrames[i - 1];
    const double dp = setup.knotPositions[i] - setup.knotPositions[i - 1];
    if (df > 1.0) {
      const double rate = dp / df;
      if (std::abs(rate - 1.0) > 1e-4) return true;
    }
  }
  return false;
}

std::shared_ptr<PreparedScript> prepareScriptFromTapes(
    const std::string& scriptPath,
    int sr,
    int64_t generation,
    int64_t originEngineFrame,
    std::shared_ptr<TapeSource> outTape,
    std::shared_ptr<TapeSource> inTape,
    std::string& err) {
  std::ifstream file(scriptPath, std::ios::binary);
  if (!file) { err = "cannot open script: " + scriptPath; return nullptr; }
  const std::string raw((std::istreambuf_iterator<char>(file)), std::istreambuf_iterator<char>());
  JsonVal root;
  JsonParser parser(raw);
  if (!parser.parse(root, err) || root.kind != JsonVal::J_OBJ) {
    err = "invalid script JSON: " + scriptPath + " (" + err + ")";
    return nullptr;
  }
  const JsonVal* geometry = root.get("renderGeometry");
  if (!geometry || geometry->kind != JsonVal::J_OBJ) {
    err = "missing renderGeometry in " + scriptPath;
    return nullptr;
  }
  render_script::CanonicalDeckSetup outSetup, inSetup;
  bitchord::loopmix::vc105::RackConfig rackConfig;
  bitchord::loopmix::Vc108RackSettings club;
  if (!render_script::validateCanonicalGeometry(root, sr, outSetup, inSetup, err) ||
      !render_script::parseVc105Rack(root, rackConfig, err) ||
      !render_script::parseVc108Rack(root, club, err)) {
    err = "validation failed (" + scriptPath + "): " + err;
    return nullptr;
  }

  auto r = std::make_unique<Renderer>(sr);
  r->setHighQuality(geometry->boolField("highQuality"));
  r->setVc105Rack(rackConfig);
  if (!r->setVc108Rack(club)) {
    err = "vc105/vc108 conflict in " + scriptPath;
    return nullptr;
  }
  if (!r->setExternalLimiter(true)) { err = "continuous engine requires the club bus"; return nullptr; }

  const int64_t outRegionStartFrame = int64_t(std::llround(outSetup.regionStartSec * sr));
  const int64_t inRegionStartFrame = int64_t(std::llround(inSetup.regionStartSec * sr));

  for (int index = 0; index < 2; ++index) {
    const auto& setup = index == 0 ? outSetup : inSetup;
    const auto& tape = index == 0 ? outTape : inTape;
    const int64_t regionStart = index == 0 ? outRegionStartFrame : inRegionStartFrame;
    auto& d = r->deck(index);
    if (regionStart < 0 || regionStart + setup.frameCount > tape->decodedFrames()) {
      err = "failed to slice tape for deck " + std::to_string(index);
      return nullptr;
    }
    d.bindTape(tape->data() + regionStart * 2, setup.frameCount);
    d.regionStart = setup.regionStartSec;
    d.loopStart = setup.loopStartFrame;
    d.loopEnd = setup.loopEndFrame;
    d.releaseAt = setup.releaseAtFrame;
    d.knotTimes = setup.knotFrames;
    d.knotPositions = setup.knotPositions;
    d.runOn = setup.runOn;
    d.stopAt = setup.stopAtMixSec;
    d.preroll = setup.prerollSec;
    d.level = setup.levelGain;
  }

  if (const JsonVal* envs = root.get("envelopes")) {
    for (const auto& lane : envs->arr) {
      const int kind = render_script::parseEnvelopeKind(lane.get("kind"));
      auto* slot = render_script::envelopeSlot(r->deck(render_script::canonicalDeckIndex(lane.get("deck"))), kind);
      if (!slot) continue;
      if (const JsonVal* ts = lane.get("timesSec")) for (const auto& t : ts->arr) slot->times.push_back(t.num);
      if (const JsonVal* vs = lane.get("values")) for (const auto& v : vs->arr) slot->values.push_back(float(v.num));
      slot->exponential = lane.boolField("exponential", kind == 2 || kind == 3);
    }
  }
  if (const auto* rackNode = root.get("vc108Rack")) {
    if (const auto* decks = rackNode->get("decks")) {
      for (int deck = 0; deck < 2 && deck < int(decks->arr.size()); ++deck) {
        if (const auto* lanes = decks->arr[deck].get("lanes")) {
          for (const auto& lane : lanes->arr) {
            auto* slot = render_script::envelopeSlot(r->deck(deck), render_script::parseEnvelopeKind(lane.get("kind")));
            if (!slot) continue;
            if (const JsonVal* ts = lane.get("timesSec")) for (const auto& t : ts->arr) slot->times.push_back(t.num);
            if (const JsonVal* vs = lane.get("values")) for (const auto& v : vs->arr) slot->values.push_back(float(v.num));
          }
        }
      }
    }
  }
  render_script::installCanonicalFx(*r, root);
  r->prepare();
  // Prime stretcher/DSP preroll [firstFrame(), 0) in uniform 1024-frame blocks off the render thread,
  // preserving any [0, tail) samples from the block crossing frame 0 so block phase matches loopmix_ab.
  std::vector<float> primedHead;
  int primedHeadFrames = 0;
  const int64_t firstF = r->firstFrame();
  if (firstF < 0) {
    std::vector<float> primeBuf(1024 * 2, 0.f);
    for (int64_t f = firstF; f < 0; f += 1024) {
      r->render(f, primeBuf.data(), 1024);
      if (f + 1024 > 0) {
        const int skip = int(-f);
        primedHeadFrames = 1024 - skip;
        primedHead.assign(primeBuf.begin() + skip * 2, primeBuf.end());
      }
    }
  }

  const double handoverMixSec = geometry->numField("handoverMixSec", outSetup.stopAtMixSec);
  const double handoverTrackSec = geometry->numField("handoverTrackSec", inSetup.regionStartSec);
  const int64_t handoverMixFrame = int64_t(std::llround(handoverMixSec * sr));
  const int64_t handoverInSourceFrame = int64_t(std::llround(handoverTrackSec * sr));
  const int64_t outStartSourceFrame = outRegionStartFrame + int64_t(std::llround(outSetup.knotPositions.front()));
  const int64_t outEndSourceFrame = outRegionStartFrame + int64_t(std::llround(outSetup.knotPositions.back()));
  const int64_t inStartSourceFrame = inRegionStartFrame + int64_t(std::llround(inSetup.knotPositions.front()));

  auto ps = std::make_shared<PreparedScript>();
  ps->scriptId = root.strField("planId", scriptPath);
  ps->generation = generation;
  ps->originEngineFrame = originEngineFrame;
  // Commit horizon: 350 ms before origin (renderAhead 300 ms + 50 ms guard), clamped >= 0.
  ps->horizonEngineFrame = std::max<int64_t>(0, originEngineFrame - int64_t(sr * 35 / 100));
  ps->endEngineFrame = originEngineFrame + handoverMixFrame;
  ps->outStartSourceFrame = outStartSourceFrame;
  ps->outEndSourceFrame = outEndSourceFrame;
  ps->inStartSourceFrame = inStartSourceFrame;
  ps->handoverInSourceFrame = handoverInSourceFrame;
  ps->handoverMixFrame = handoverMixFrame;
  ps->outUsesStretch = deckUsesStretch(outSetup);
  ps->inUsesStretch = deckUsesStretch(inSetup);
  ps->primedHead = std::move(primedHead);
  ps->primedHeadFrames = primedHeadFrames;
  ps->outTape = std::move(outTape);
  ps->inTape = std::move(inTape);
  ps->renderer = std::move(r);
  return ps;
}

const char* eventTypeName(EngineEvent::Type t) {
  switch (t) {
    case EngineEvent::Type::SCRIPT_ARMED: return "SCRIPT_ARMED";
    case EngineEvent::Type::SWAP_REFUSED: return "SWAP_REFUSED";
    case EngineEvent::Type::SCRIPT_COMMITTED: return "SCRIPT_COMMITTED";
    case EngineEvent::Type::SCRIPT_STARTED: return "SCRIPT_STARTED";
    case EngineEvent::Type::FIRST_IN_AUDIBLE: return "FIRST_IN_AUDIBLE";
    case EngineEvent::Type::HANDOVER: return "HANDOVER";
    case EngineEvent::Type::SCRIPT_ENDED: return "SCRIPT_ENDED";
    case EngineEvent::Type::DECK_ROLES_SWAPPED: return "DECK_ROLES_SWAPPED";
    case EngineEvent::Type::GAPLESS_BOUNDARY: return "GAPLESS_BOUNDARY";
    case EngineEvent::Type::TAPE_STARVED: return "TAPE_STARVED";
  }
  return "UNKNOWN";
}

std::string jsonEscape(const std::string& s) {
  std::string out;
  out.reserve(s.size() + 4);
  for (char c : s) {
    if (c == '"' || c == '\\') out.push_back('\\');
    out.push_back(c);
  }
  return out;
}

}  // namespace

int main(int argc, char** argv) {
  int sr = 48000;
  std::vector<std::string> tapePaths;
  std::vector<std::string> scriptPaths;
  std::string outWavPath;
  std::string eventsJsonPath;
  std::string joinsCsvPath;
  std::string soloCheckPath;

  for (int i = 1; i < argc; ++i) {
    const std::string arg = argv[i];
    auto next = [&]() -> std::string {
      if (i + 1 >= argc) { std::fprintf(stderr, "missing value for %s\n", arg.c_str()); std::exit(2); }
      return argv[++i];
    };
    if (arg == "--rate") sr = std::stoi(next());
    else if (arg == "--tape") tapePaths.push_back(next());
    else if (arg == "--script") scriptPaths.push_back(next());
    else if (arg == "--out") outWavPath = next();
    else if (arg == "--events") eventsJsonPath = next();
    else if (arg == "--joins-csv") joinsCsvPath = next();
    else if (arg == "--solo-check") soloCheckPath = next();
    else {
      std::fprintf(stderr, "unknown argument: %s\n", arg.c_str());
      return 2;
    }
  }

  if (tapePaths.size() < 2 || outWavPath.empty() || eventsJsonPath.empty()) {
    std::fprintf(stderr,
        "Usage: loopmix_queue --rate <Hz> --tape t1.f32 --tape t2.f32 [...] "
        "[--script s12.json ...] --out queue.wav --events events.json "
        "[--joins-csv joins.csv] [--solo-check solo.json]\n");
    return 2;
  }

  // Open all tapes via read-only mmap.
  std::vector<std::shared_ptr<TapeSource>> tapes;
  for (const auto& p : tapePaths) {
    auto t = std::make_shared<TapeSource>();
    std::string err;
    if (!t->openMmap(p, sr, err)) {
      std::fprintf(stderr, "error: %s\n", err.c_str());
      return 1;
    }
    tapes.push_back(std::move(t));
  }

  ContinuousEngine engine(sr, -1.0f);
  engine.loadActiveDeck(tapes[0], 0, 1.0f);
  std::vector<EngineEvent> events;
  auto drainEvents = [&] {
    EngineEvent event;
    while (engine.popEvent(event)) events.push_back(event);
    engine.collectRetired();
  };

  std::vector<float> allOut;
  std::vector<float> blockOut(4096 * 2, 0.f);
  std::vector<float> blockPre(4096 * 2, 0.f);

  // Solo bit-exactness verification counters (Acceptance #2).
  int64_t soloFramesChecked = 0;
  int64_t soloFramesBitExact = 0;
  float soloMaxAbsDiff = 0.f;

  // Render across all boundaries: track k -> track k+1.
  for (size_t b = 0; b + 1 < tapes.size(); ++b) {
    const std::string sp = b < scriptPaths.size() ? scriptPaths[b] : "";
    if (!sp.empty() && sp != "gapless") {
      // Peek script's outStartSourceFrame to compute exact originEngineFrame on the continuous clock.
      std::string err;
      // First parse with origin=0 to read outStartSourceFrame cleanly, or read directly:
      auto tmp = prepareScriptFromTapes(sp, sr, int64_t(b + 1), 0, tapes[b], tapes[b + 1], err);
      if (!tmp) {
        std::fprintf(stderr, "error preparing script %zu (%s): %s\n", b, sp.c_str(), err.c_str());
        return 1;
      }
      const int64_t curSrc = engine.currentSourceFrame();
      if (tmp->outStartSourceFrame < curSrc) {
        std::fprintf(stderr, "error: script %zu outStartSourceFrame (%lld) < currentSourceFrame (%lld)\n",
                     b, (long long)tmp->outStartSourceFrame, (long long)curSrc);
        return 1;
      }
      const int64_t leadFrames = tmp->outStartSourceFrame - curSrc;
      const int64_t origin = engine.engineFrame() + leadFrames;
      tmp->originEngineFrame = origin;
      tmp->horizonEngineFrame = std::max<int64_t>(engine.engineFrame() + 1, origin - int64_t(sr * 35 / 100));
      tmp->endEngineFrame = origin + tmp->handoverMixFrame;

      if (!engine.armScript(tmp)) {
        std::fprintf(stderr, "error: armScript refused for boundary %zu\n", b);
        return 1;
      }

      // Render solo + script until HANDOVER event for this boundary arrives.
      const size_t prevEvents = events.size();
      bool handedOver = false;
      while (!handedOver) {
        const int64_t srcBefore = engine.currentSourceFrame();
        const int64_t efBefore = engine.engineFrame();
        const bool isPureSolo = efBefore + 1024 <= origin && efBefore >= (b == 0 ? 0 : (efBefore + 1));
        const int chunk = (efBefore < origin) ? int(std::min<int64_t>(1024, origin - efBefore)) : 1024;
        engine.renderBlock(blockOut.data(), chunk, blockPre.data());
        drainEvents();
        allOut.insert(allOut.end(), blockOut.begin(), blockOut.begin() + chunk * 2);

        // Verify bit-for-bit solo transparency before the limiter on pure solo blocks
        // (outside the 10 ms post-script crossfade).
        if (efBefore < origin && (b == 0 || (!events.empty() && efBefore - events.back().engineFrame > sr / 50))) {
          const float* td = tapes[b]->data();
          for (int i = 0; i < chunk; ++i) {
            const int64_t sf = srcBefore + i;
            if (sf >= 0 && sf < tapes[b]->totalFrames()) {
              const float refL = td[static_cast<size_t>(sf) * 2];
              const float refR = td[static_cast<size_t>(sf) * 2 + 1];
              const float dL = std::abs(blockPre[static_cast<size_t>(i) * 2] - refL);
              const float dR = std::abs(blockPre[static_cast<size_t>(i) * 2 + 1] - refR);
              soloMaxAbsDiff = std::max(soloMaxAbsDiff, std::max(dL, dR));
              if (dL == 0.f && dR == 0.f) soloFramesBitExact++;
              soloFramesChecked++;
            }
          }
        }

        for (size_t ei = prevEvents; ei < events.size(); ++ei) {
          if (events[ei].type == EngineEvent::Type::HANDOVER) {
            handedOver = true;
            break;
          }
        }
        if (engine.isFinished()) break;
      }
    } else {
      // Gapless boundary.
      engine.loadNextDeck(tapes[b + 1], 0, 1.0f);
      const size_t prevEvents = events.size();
      bool crossed = false;
      while (!crossed && !engine.isFinished()) {
        engine.renderBlock(blockOut.data(), 4096, blockPre.data());
        drainEvents();
        allOut.insert(allOut.end(), blockOut.begin(), blockOut.end());
        for (size_t ei = prevEvents; ei < events.size(); ++ei) {
          if (events[ei].type == EngineEvent::Type::GAPLESS_BOUNDARY) {
            crossed = true;
            break;
          }
        }
      }
    }
  }

  // Render remaining solo of final track through EOF + 144-frame limiter flush.
  while (!engine.isFinished()) {
    engine.renderBlock(blockOut.data(), 4096, blockPre.data());
    drainEvents();
    allOut.insert(allOut.end(), blockOut.begin(), blockOut.end());
  }
  const int tailFrames = engine.limiterLatencyFrames();
  if (tailFrames > 0) {
    engine.renderBlock(blockOut.data(), tailFrames, blockPre.data());
    allOut.insert(allOut.end(), blockOut.begin(), blockOut.begin() + tailFrames * 2);
  }

  const int64_t totalFrames = int64_t(allOut.size() / 2);
  if (!writeStereoPcm16Wav(outWavPath, sr, allOut.data(), totalFrames)) {
    std::fprintf(stderr, "error: failed to write WAV %s\n", outWavPath.c_str());
    return 1;
  }

  // Write events.json.
  {
    std::ofstream ef(eventsJsonPath);
    ef << "{\n  \"sampleRate\": " << sr
       << ",\n  \"totalFrames\": " << totalFrames
       << ",\n  \"limiterLatencyFrames\": " << engine.limiterLatencyFrames()
       << ",\n  \"soloFramesChecked\": " << soloFramesChecked
       << ",\n  \"soloFramesBitExact\": " << soloFramesBitExact
       << ",\n  \"soloMaxAbsDiff\": " << soloMaxAbsDiff
       << ",\n  \"events\": [\n";
    for (size_t i = 0; i < events.size(); ++i) {
      const auto& ev = events[i];
      ef << "    {\"type\": \"" << eventTypeName(ev.type)
         << "\", \"engineFrame\": " << ev.engineFrame
         << ", \"generation\": " << ev.generation
         << ", \"scriptId\": \"" << jsonEscape(ev.scriptId)
         << "\", \"trackOutId\": \"" << jsonEscape(ev.trackOutId)
         << "\", \"trackInId\": \"" << jsonEscape(ev.trackInId)
         << "\", \"detail\": \"" << jsonEscape(ev.detail) << "\"";
      if (ev.hasTerminal) {
        ef << ", \"terminal\": {"
           << "\"firstStillPlayableInFrame\": " << ev.terminal.firstStillPlayableInFrame
           << ", \"outConsumedStartFrame\": " << ev.terminal.outConsumedStartFrame
           << ", \"outConsumedEndFrame\": " << ev.terminal.outConsumedEndFrame
           << ", \"inConsumedStartFrame\": " << ev.terminal.inConsumedStartFrame
           << ", \"inConsumedEndFrame\": " << ev.terminal.inConsumedEndFrame
           << ", \"handoverRenderFrame\": " << ev.terminal.handoverRenderFrame
           << "}";
      }
      ef << "}" << (i + 1 < events.size() ? "," : "") << "\n";
    }
    ef << "  ]\n}\n";
  }

  // Write joins.csv: measure sample-step at every SCRIPT_STARTED / HANDOVER / GAPLESS_BOUNDARY
  // accounting for the constant 144-frame limiter latency!
  if (!joinsCsvPath.empty()) {
    std::ofstream jf(joinsCsvPath);
    jf << "event_type,script_id,engine_frame,output_frame,join_step,local_max_step_10ms,ratio,rms_before_10ms_db,rms_after_10ms_db,rms_delta_db,pass\n";
    const int win = sr / 100;  // 10 ms
    const int lat = engine.limiterLatencyFrames();
    for (const auto& ev : events) {
      if (ev.type != EngineEvent::Type::SCRIPT_STARTED &&
          ev.type != EngineEvent::Type::HANDOVER &&
          ev.type != EngineEvent::Type::GAPLESS_BOUNDARY) continue;
      const int64_t f = ev.engineFrame + lat;
      if (f <= win || f + win >= totalFrames) continue;
      auto stepAt = [&](int64_t idx) {
        const float dL = std::abs(allOut[size_t(idx) * 2] - allOut[size_t(idx - 1) * 2]);
        const float dR = std::abs(allOut[size_t(idx) * 2 + 1] - allOut[size_t(idx - 1) * 2 + 1]);
        return std::max(dL, dR);
      };
      const float joinStep = stepAt(f);
      float localMax = 1e-6f;
      for (int64_t k = f - win; k <= f + win; ++k) {
        if (k == f) continue;
        localMax = std::max(localMax, stepAt(k));
      }
      auto rmsDb = [&](int64_t s, int64_t e) {
        double acc = 0.0;
        for (int64_t k = s; k < e; ++k) {
          const double l = allOut[size_t(k) * 2];
          const double r = allOut[size_t(k) * 2 + 1];
          acc += 0.5 * (l * l + r * r);
        }
        const double mean = acc / std::max<int64_t>(1, e - s);
        return 10.0 * std::log10(std::max(mean, 1e-12));
      };
      const double rBefore = rmsDb(f - win, f);
      const double rAfter = rmsDb(f, f + win);
      const double ratio = double(joinStep) / double(localMax);
      const bool pass = (joinStep <= localMax * 1.05f);
      jf << eventTypeName(ev.type) << "," << ev.scriptId << "," << ev.engineFrame << "," << f << ","
         << joinStep << "," << localMax << "," << ratio << ","
         << rBefore << "," << rAfter << "," << (rAfter - rBefore) << ","
         << (pass ? "PASS" : "CHECK") << "\n";
    }
  }

  std::printf("rendered %s frames=%lld sr=%d solo_bit_exact=%lld/%lld max_diff=%.9g\n",
              outWavPath.c_str(), (long long)totalFrames, sr,
              (long long)soloFramesBitExact, (long long)soloFramesChecked, soloMaxAbsDiff);
  return 0;
}
