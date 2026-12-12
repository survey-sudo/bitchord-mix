// Bounded single-producer/single-consumer queues. No allocation or blocking.
#pragma once
#include <array>
#include <atomic>
#include <cstddef>
#include <type_traits>

namespace bitchord::loopmix {
template <class T, size_t Capacity> class SpscRing {
  static_assert(Capacity > 1 && std::is_trivially_copyable_v<T>);
 public:
  bool push(const T& value) {
    const size_t w = write_.load(std::memory_order_relaxed);
    const size_t next = (w + 1) % Capacity;
    if (next == read_.load(std::memory_order_acquire)) return false;
    data_[w] = value;
    write_.store(next, std::memory_order_release);
    return true;
  }
  bool pop(T& value) {
    const size_t r = read_.load(std::memory_order_relaxed);
    if (r == write_.load(std::memory_order_acquire)) return false;
    value = data_[r];
    read_.store((r + 1) % Capacity, std::memory_order_release);
    return true;
  }
 private:
  std::array<T, Capacity> data_{};
  alignas(64) std::atomic<size_t> write_{0};
  alignas(64) std::atomic<size_t> read_{0};
};
}  // namespace bitchord::loopmix
