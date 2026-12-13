# PFFFT (single precision)

Unmodified float implementation, SIMD headers and FFTPACK-derived BSD license
from [marton78/pffft v1.3.2](https://github.com/marton78/pffft/tree/74d3570c5f291814454447888ae6bcc4d986b4e3).
`pffft.h` is upstream `include/pffft/pffft.h`; the C translation units and
private headers are from `src/`. The adapter builds these as C and uses the
upstream SIMD selection (AArch64 NEON on Android, SSE on x86-64).
