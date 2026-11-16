// Minimal arm64 ELF64 reader for locaccel target location.
// Handles: PT_LOAD segment mapping (file offset <-> vaddr), .symtab symbol
// lookup, raw byte search for typeinfo name strings, and a tiny BL/B decoder
// for call-graph walking. No relocation parsing needed.
#pragma once

#include <cstdint>
#include <cstddef>
#include <cstring>
#include <string>
#include <vector>

namespace locaccel {

class ElfImage {
public:
    bool load(const char* path, std::string* error);

    // vaddr <-> file offset
    bool vaddr_to_off(uint64_t vaddr, uint64_t* off) const;
    uint64_t off_to_vaddr(uint64_t off) const;

    const uint8_t* data() const { return data_.data(); }
    uint64_t size() const { return size_; }
    uint64_t textVaddr() const { return text_.vaddr; }
    uint64_t textOff() const { return text_.off; }
    uint64_t textSize() const { return text_.filesz; }

    // Search raw image bytes for a pattern; returns file offsets.
    std::vector<uint64_t> find_bytes(const void* pat, size_t len) const;

    // Find a null-terminated string in the image; returns file offset.
    uint64_t find_cstr(const std::string& s) const;

    // Read u32 at file offset.
    bool read_u32(uint64_t off, uint32_t* out) const;
    bool read_u64(uint64_t off, uint64_t* out) const;

    // .symtab entries: {nameOff, info, other, shndx, value, size}.
    struct Sym {
        uint32_t name;
        uint8_t info;
        uint16_t shndx;
        uint64_t value;
        uint64_t size;
        std::string nameStr;
    };
    const std::vector<Sym>& symbols() const { return symbols_; }
    uint64_t find_symbol(const std::string& mangled) const;

private:
    struct Segment { uint64_t vaddr, off, filesz, memsz; };
    uint64_t vaddr_base(const Segment& s, uint64_t off) const {
        return s.vaddr + (off - s.off);
    }
    bool mapsSegment(uint64_t vaddr) const;

    std::vector<uint8_t> data_;
    uint64_t size_ = 0;
    std::vector<Segment> loadSegments_;
    struct Section { uint64_t off, vaddr, filesz; } text_;
    std::vector<Sym> symbols_;
    std::string strtab_;
};

// arm64 branch decoding: given image + function start vaddr + size, decode all
// BL targets (B/BL immediate). Returns runtime vaddrs.
std::vector<uint64_t> decode_branches(const ElfImage& img, uint64_t funcVaddr, uint64_t funcSize);

} // namespace locaccel
