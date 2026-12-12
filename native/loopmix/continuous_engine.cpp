// BitChord E0: persistent native two-deck continuous mixer engine implementation.
// Copyright (C) 2026 Kushagra Singh. GPL-3.0-or-later, with the rest of BitChord.

#include "loopmix/continuous_engine.h"

#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <cstring>

namespace bitchord::loopmix {

namespace {
constexpr float kHalfPi = 1.5707963267948966f;
constexpr int kMaxBlockFrames = 1024;
}  // namespace

TapeSource::~TapeSource() { close(); }

void TapeSource::close() {
  if (mapped_ != nullptr && mapped_ != MAP_FAILED) {
    munmap(mapped_, mappedBytes_);
  }
  mapped_ = nullptr;
  mappedBytes_ = 0;
  if (fd_ >= 0) {
    ::close(fd_);
    fd_ = -1;
  }
  data_ = nullptr;
  totalFrames_ = 0;
  decodedFrames_.store(0, std::memory_order_release);
}

bool TapeSource::openMmap(const std::string& path, int sampleRate, std::string& err) {
  close();
  if (sampleRate <= 0) {
    err = "invalid sampleRate";
    return false;
  }
  const int fd = ::open(path.c_str(), O_RDONLY);
  if (fd < 0) {
    err = "cannot open tape: " + path;
    return false;
  }
  struct stat st {};
  if (fstat(fd, &st) != 0 || st.st_size <= 0 || (st.st_size % (2 * sizeof(float))) != 0) {
    ::close(fd);
    err = "invalid tape file size (must be non-empty stereo float32): " + path;
    return false;
  }
  const size_t bytes = static_cast<size_t>(st.st_size);
  void* ptr = mmap(nullptr, bytes, PROT_READ, MAP_PRIVATE, fd, 0);
  if (ptr == MAP_FAILED) {
    ::close(fd);
    err = "mmap failed for tape: " + path;
    return false;
  }
  madvise(ptr, bytes, MADV_SEQUENTIAL);
  fd_ = fd;
  mapped_ = ptr;
  mappedBytes_ = bytes;
  data_ = reinterpret_cast<const float*>(ptr);
  totalFrames_ = static_cast<int64_t>(bytes / (2 * sizeof(float)));
  decodedFrames_.store(totalFrames_, std::memory_order_release);
  sampleRate_ = sampleRate;
  id_ = path;
  return true;
}

void TapeSource::openOwned(std::vector<float> interleaved, int sampleRate, const std::string& id) {
  close();
  owned_ = std::move(interleaved);
  data_ = owned_.empty() ? nullptr : owned_.data();
  totalFrames_ = static_cast<int64_t>(owned_.size() / 2);
  decodedFrames_.store(totalFrames_, std::memory_order_release);
  sampleRate_ = sampleRate;
  id_ = id;
}

bool TapeSource::slicePlanar(int64_t startFrame, int count,
                             std::vector<float>& left, std::vector<float>& right) const {
  if (!valid() || count <= 0) return false;
  left.assign(static_cast<size_t>(count), 0.f);
  right.assign(static_cast<size_t>(count), 0.f);
  const int64_t cov = decodedFrames_.load(std::memory_order_acquire);
  for (int i = 0; i < count; ++i) {
    const int64_t f = startFrame + i;
    if (f >= 0 && f < totalFrames_ && f < cov) {
      const size_t idx = static_cast<size_t>(f) * 2;
      left[static_cast<size_t>(i)] = data_[idx];
      right[static_cast<size_t>(i)] = data_[idx + 1];
    }
  }
  return true;
}

ContinuousEngine::ContinuousEngine(int sampleRate, float /*ceilingDbtp*/)
    : sampleRate_(sampleRate),
      joinFadeFrames_(std::max(1, sampleRate / 100)) {
  limiter_.prepare(sampleRate_);
  scriptBuf_.resize(static_cast<size_t>(kMaxBlockFrames) * 2, 0.f);
}

void ContinuousEngine::loadActiveDeck(std::shared_ptr<TapeSource> tape, int64_t startSourceFrame, float gain) {
  decks_[activeDeck_].tape = std::move(tape);
  decks_[activeDeck_].sourceFrame = startSourceFrame;
  decks_[activeDeck_].gain = gain;
  finished_ = false;
}

void ContinuousEngine::loadNextDeck(std::shared_ptr<TapeSource> tape, int64_t startSourceFrame, float gain) {
  const int next = 1 - activeDeck_;
  decks_[next].tape = std::move(tape);
  decks_[next].sourceFrame = startSourceFrame;
  decks_[next].gain = gain;
}

void ContinuousEngine::emit(EngineEvent ev) {
  events_.push_back(std::move(ev));
}

bool ContinuousEngine::armScript(std::shared_ptr<PreparedScript> script) {
  if (!script || !script->renderer) {
    emit(EngineEvent{EngineEvent::Type::SWAP_REFUSED, engineFrame_, script ? script->generation : 0,
                     script ? script->scriptId : "", "", "", "null_script", false, {}});
    return false;
  }
  if (armedScript_ && scriptCommitted_) {
    emit(EngineEvent{EngineEvent::Type::SWAP_REFUSED, engineFrame_, script->generation,
                     script->scriptId,
                     script->outTape ? script->outTape->id() : "",
                     script->inTape ? script->inTape->id() : "",
                     "already_committed", false, {}});
    return false;
  }
  if (script->horizonEngineFrame <= engineFrame_ || script->originEngineFrame < engineFrame_) {
    emit(EngineEvent{EngineEvent::Type::SWAP_REFUSED, engineFrame_, script->generation,
                     script->scriptId,
                     script->outTape ? script->outTape->id() : "",
                     script->inTape ? script->inTape->id() : "",
                     "past_horizon", false, {}});
    return false;
  }
  script->nextRenderFrame = script->primedHeadFrames;
  script->chunkReadPos = 0;
  script->chunkValidFrames = 0;
  armedScript_ = std::move(script);
  scriptCommitted_ = false;
  emit(EngineEvent{EngineEvent::Type::SCRIPT_ARMED, engineFrame_, armedScript_->generation,
                   armedScript_->scriptId,
                   armedScript_->outTape ? armedScript_->outTape->id() : "",
                   armedScript_->inTape ? armedScript_->inTape->id() : "",
                   "", false, {}});
  return true;
}

bool ContinuousEngine::withdrawScript(int64_t generation) {
  if (!armedScript_) return false;
  if (scriptCommitted_ || engineFrame_ >= armedScript_->horizonEngineFrame) return false;
  if (armedScript_->generation != generation) return false;
  armedScript_.reset();
  return true;
}

namespace {

void renderFromPreparedScript(PreparedScript& s, int64_t localFrame, float* dst, int count) {
  int done = 0;
  int64_t cur = localFrame;
  while (done < count) {
    if (cur < s.primedHeadFrames) {
      const int take = std::min(count - done, static_cast<int>(s.primedHeadFrames - cur));
      std::memcpy(dst + static_cast<size_t>(done) * 2,
                  s.primedHead.data() + static_cast<size_t>(cur) * 2,
                  static_cast<size_t>(take) * 2 * sizeof(float));
      done += take;
      cur += take;
      continue;
    }
    if (s.chunkReadPos >= s.chunkValidFrames) {
      s.renderer->render(s.nextRenderFrame, s.chunkBuf.data(), PreparedScript::kRenderChunkFrames);
      s.nextRenderFrame += PreparedScript::kRenderChunkFrames;
      s.chunkReadPos = 0;
      s.chunkValidFrames = PreparedScript::kRenderChunkFrames;
    }
    const int avail = s.chunkValidFrames - s.chunkReadPos;
    const int take = std::min(count - done, avail);
    std::memcpy(dst + static_cast<size_t>(done) * 2,
                s.chunkBuf.data() + static_cast<size_t>(s.chunkReadPos) * 2,
                static_cast<size_t>(take) * 2 * sizeof(float));
    s.chunkReadPos += take;
    done += take;
    cur += take;
  }
}

}  // namespace

bool ContinuousEngine::renderBlock(float* outInterleaved, int frames, float* preLimiterInterleaved) {
  if (frames <= 0 || outInterleaved == nullptr) return !finished_;
  [[maybe_unused]] const vc108::ScopedFtz ftz;

  int offset = 0;
  while (offset < frames) {
    const int chunk = std::min(frames - offset, kMaxBlockFrames);

    // Check commit horizon on armed script.
    if (armedScript_ && !scriptCommitted_ && engineFrame_ >= armedScript_->horizonEngineFrame) {
      scriptCommitted_ = true;
      emit(EngineEvent{EngineEvent::Type::SCRIPT_COMMITTED, engineFrame_, armedScript_->generation,
                       armedScript_->scriptId,
                       armedScript_->outTape ? armedScript_->outTape->id() : "",
                       armedScript_->inTape ? armedScript_->inTape->id() : "",
                       "", false, {}});
    }

    // Determine largest contiguous sub-chunk before the next state transition.
    int sub = chunk;
    if (!runningScript_ && armedScript_) {
      if (engineFrame_ < armedScript_->originEngineFrame) {
        const int64_t toOrigin = armedScript_->originEngineFrame - engineFrame_;
        if (toOrigin < sub) sub = static_cast<int>(toOrigin);
      } else {
        // Start script at exact originEngineFrame.
        runningScript_ = std::move(armedScript_);
        scriptCommitted_ = true;
        emit(EngineEvent{EngineEvent::Type::SCRIPT_STARTED, engineFrame_, runningScript_->generation,
                         runningScript_->scriptId,
                         runningScript_->outTape ? runningScript_->outTape->id() : "",
                         runningScript_->inTape ? runningScript_->inTape->id() : "",
                         "", false, {}});
      }
    }

    if (runningScript_) {
      const int64_t remaining = runningScript_->endEngineFrame - engineFrame_;
      if (remaining <= 0) {
        // Complete script & swap active deck to B at exact handoverInSourceFrame.
        auto done = std::move(runningScript_);
        const int nextDeck = 1 - activeDeck_;
        if (done->inTape) {
          decks_[nextDeck].tape = done->inTape;
        }
        decks_[nextDeck].sourceFrame = done->handoverInSourceFrame;
        decks_[nextDeck].gain = 1.0f;
        // Release outgoing deck slot.
        decks_[activeDeck_].tape.reset();
        decks_[activeDeck_].sourceFrame = 0;
        activeDeck_ = nextDeck;

        ObservedTerminalHandoff term{};
        term.firstStillPlayableInFrame = done->handoverInSourceFrame;
        term.outConsumedStartFrame = done->outStartSourceFrame;
        term.outConsumedEndFrame = done->outEndSourceFrame;
        term.inConsumedStartFrame = done->inStartSourceFrame;
        term.inConsumedEndFrame = done->handoverInSourceFrame;
        term.handoverRenderFrame = done->handoverMixFrame;

        emit(EngineEvent{EngineEvent::Type::HANDOVER, engineFrame_, done->generation,
                         done->scriptId,
                         done->outTape ? done->outTape->id() : "",
                         done->inTape ? done->inTape->id() : "",
                         "", true, term});

        // If Deck B was stretched, keep a 10 ms equal-power crossfade back to kUnity.
        if (done->inUsesStretch && joinFadeFrames_ > 0) {
          fadingOutScript_ = std::move(done);
          fadingOutScriptNextFrame_ = fadingOutScript_->handoverMixFrame;
          postScriptFadeTotal_ = joinFadeFrames_;
          postScriptFadeRemaining_ = joinFadeFrames_;
        }
        continue;
      }
      if (remaining < sub) sub = static_cast<int>(remaining);
    }

    if (runningScript_) {
      const int64_t localFrame = engineFrame_ - runningScript_->originEngineFrame;
      renderFromPreparedScript(*runningScript_, localFrame, scriptBuf_.data(), sub);

      // Optional 10 ms equal-power unity -> script crossfade at origin if outgoing deck uses stretch.
      const bool doOriginFade = runningScript_->outUsesStretch && localFrame < joinFadeFrames_;
      DeckSlot& outDeck = decks_[activeDeck_];
      for (int i = 0; i < sub; ++i) {
        float preL = scriptBuf_[static_cast<size_t>(i) * 2];
        float preR = scriptBuf_[static_cast<size_t>(i) * 2 + 1];
        if (doOriginFade && (localFrame + i) < joinFadeFrames_ && outDeck.tape) {
          float soloL = 0.f, soloR = 0.f;
          bool starved = false;
          outDeck.tape->readFrame(outDeck.sourceFrame, soloL, soloR, starved);
          soloL *= outDeck.gain;
          soloR *= outDeck.gain;
          const float u = static_cast<float>(localFrame + i) / static_cast<float>(joinFadeFrames_);
          const float wSolo = std::cos(u * kHalfPi);
          const float wScript = std::sin(u * kHalfPi);
          preL = wSolo * soloL + wScript * preL;
          preR = wSolo * soloR + wScript * preR;
        }
        outDeck.sourceFrame++;

        if (preLimiterInterleaved != nullptr) {
          preLimiterInterleaved[2 * (offset + i)] = preL;
          preLimiterInterleaved[2 * (offset + i) + 1] = preR;
        }
        const auto limited = limiter_.process(vc108::Stereo{preL, preR});
        outInterleaved[2 * (offset + i)] = limited.left;
        outInterleaved[2 * (offset + i) + 1] = limited.right;
      }
      engineFrame_ += sub;
      offset += sub;
      continue;
    }

    // SOLO mode (kUnity): bit-exact tape * gain before the single persistent limiter.
    DeckSlot& cur = decks_[activeDeck_];
    if (!cur.tape || cur.sourceFrame >= cur.tape->totalFrames()) {
      // Check gapless handoff to standby deck.
      const int nextDeck = 1 - activeDeck_;
      if (decks_[nextDeck].tape && decks_[nextDeck].sourceFrame < decks_[nextDeck].tape->totalFrames()) {
        const std::string outId = cur.tape ? cur.tape->id() : "";
        const std::string inId = decks_[nextDeck].tape->id();
        cur.tape.reset();
        cur.sourceFrame = 0;
        activeDeck_ = nextDeck;
        emit(EngineEvent{EngineEvent::Type::GAPLESS_BOUNDARY, engineFrame_, 0, "", outId, inId, "gapless", false, {}});
        continue;
      }
      // End of queue: render zeros through persistent limiter so tail flushes cleanly.
      finished_ = true;
      for (int i = 0; i < sub; ++i) {
        if (preLimiterInterleaved != nullptr) {
          preLimiterInterleaved[2 * (offset + i)] = 0.f;
          preLimiterInterleaved[2 * (offset + i) + 1] = 0.f;
        }
        const auto limited = limiter_.process(vc108::Stereo{0.f, 0.f});
        outInterleaved[2 * (offset + i)] = limited.left;
        outInterleaved[2 * (offset + i) + 1] = limited.right;
      }
      engineFrame_ += sub;
      offset += sub;
      continue;
    }

    // Limit sub-chunk to remaining frames in current tape.
    const int64_t tapeRem = cur.tape->totalFrames() - cur.sourceFrame;
    if (tapeRem < sub) sub = static_cast<int>(tapeRem);

    // Optional post-script 10 ms equal-power crossfade back to kUnity.
    int fadeSub = 0;
    if (postScriptFadeRemaining_ > 0 && fadingOutScript_) {
      fadeSub = std::min(sub, postScriptFadeRemaining_);
      renderFromPreparedScript(*fadingOutScript_, fadingOutScriptNextFrame_, scriptBuf_.data(), fadeSub);
      fadingOutScriptNextFrame_ += fadeSub;
    }

    bool starvedBlock = false;
    for (int i = 0; i < sub; ++i) {
      float preL = 0.f, preR = 0.f;
      cur.tape->readFrame(cur.sourceFrame, preL, preR, starvedBlock);
      preL *= cur.gain;
      preR *= cur.gain;
      cur.sourceFrame++;

      if (i < fadeSub) {
        const int doneF = postScriptFadeTotal_ - postScriptFadeRemaining_;
        const float u = static_cast<float>(doneF) / static_cast<float>(postScriptFadeTotal_);
        const float wScript = std::cos(u * kHalfPi);
        const float wSolo = std::sin(u * kHalfPi);
        preL = wScript * scriptBuf_[static_cast<size_t>(i) * 2] + wSolo * preL;
        preR = wScript * scriptBuf_[static_cast<size_t>(i) * 2 + 1] + wSolo * preR;
        postScriptFadeRemaining_--;
        if (postScriptFadeRemaining_ == 0) {
          fadingOutScript_.reset();
        }
      }

      if (preLimiterInterleaved != nullptr) {
        preLimiterInterleaved[2 * (offset + i)] = preL;
        preLimiterInterleaved[2 * (offset + i) + 1] = preR;
      }
      const auto limited = limiter_.process(vc108::Stereo{preL, preR});
      outInterleaved[2 * (offset + i)] = limited.left;
      outInterleaved[2 * (offset + i) + 1] = limited.right;
    }
    if (starvedBlock) {
      emit(EngineEvent{EngineEvent::Type::TAPE_STARVED, engineFrame_, 0, "",
                       cur.tape ? cur.tape->id() : "", "", "read_past_watermark", false, {}});
    }
    engineFrame_ += sub;
    offset += sub;
  }
  return !finished_;
}

}  // namespace bitchord::loopmix
