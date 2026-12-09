// Pacer native global-sensor injector — ELF inspector SCAFFOLD (not yet built).
//
// Produces the structural facts core-motion's NativeSensorCompat::match needs, WITHOUT
// guessing from the OS version name (LocationSpoofer's hard-won rule):
//   - which of the dispatch functions exist (dynsym names),
//   - the detected ASensorEvent struct field offsets / sizes,
//   - a hash of the loaded code span the offsets were derived from (drift guard).
//
// The JVM turns this into a FirmwareSignature and matches it against shipped/downloaded
// CompatTemplates; only a MATCH unlocks patching. This file is reference only.

#include <cstdint>
#include <cstddef>
#include <cstring>
#include <string>
#include <vector>

namespace pacer {

struct FirmwareSignatureC {
    std::vector<std::string> functions;    // e.g. "...SensorEventConnection10sendEvents..."
    std::vector<std::string> structFields; // e.g. "ASensorEvent.timestamp@8:i64"
    uint64_t codeHash = 0;                 // FNV-1a over the relevant .text span
    int32_t androidSdk = 0;                // hint only, never the primary key
};

// FNV-1a 64-bit, the drift guard. Stable, dependency-free.
inline uint64_t fnv1a(const uint8_t* p, size_t n) {
    uint64_t h = 1469598103934665603ull;
    for (size_t i = 0; i < n; ++i) { h ^= p[i]; h *= 1099511628211ull; }
    return h;
}

// Locate a symbol in the dynamic symbol table of an already-loaded library. Reference
// approach: dlopen the vendor libsensorservice, walk the ELF header at its base, collect
// the needed dynsym names. Real implementation uses <elf.h>; omitted for brevity.
FirmwareSignatureC inspect_loaded(const char* libPath, const char* symbolHint);

} // namespace pacer
