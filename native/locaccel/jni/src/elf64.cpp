#include "elf64.h"

#include <algorithm>
#include <cstdio>

namespace locaccel {

bool ElfImage::load(const char* path, std::string* error) {
    FILE* f = fopen(path, "rb");
    if (!f) { *error = "library-read-failed"; return false; }
    fseek(f, 0, SEEK_END);
    long len = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (len <= 0 || len > 128 * 1024 * 1024) { fclose(f); *error = "elf-invalid"; return false; }
    data_.resize(static_cast<size_t>(len));
    if (fread(data_.data(), 1, static_cast<size_t>(len), f) != static_cast<size_t>(len)) {
        fclose(f); *error = "elf-invalid"; return false;
    }
    fclose(f);
    size_ = static_cast<uint64_t>(len);

    if (data_.size() < 64 || memcmp(data_.data(), "\x7f" "ELF", 4) != 0 || data_[4] != 2) {
        *error = "elf-invalid"; return false;
    }
    const uint64_t phoff = *reinterpret_cast<const uint64_t*>(data_.data() + 32);
    const uint16_t phentsize = static_cast<uint16_t>(data_[54]) | (static_cast<uint16_t>(data_[55]) << 8);
    const uint16_t phnum = static_cast<uint16_t>(data_[56]) | (static_cast<uint16_t>(data_[57]) << 8);
    if (phentsize < 56 || phoff + static_cast<uint64_t>(phnum) * phentsize > size_) {
        *error = "elf-invalid"; return false;
    }
    for (uint16_t i = 0; i < phnum; ++i) {
        const uint8_t* ph = data_.data() + phoff + static_cast<size_t>(i) * phentsize;
        const uint32_t type = *reinterpret_cast<const uint32_t*>(ph);
        if (type != 1) continue; // PT_LOAD
        Segment s;
        s.off = *reinterpret_cast<const uint64_t*>(ph + 8);
        s.vaddr = *reinterpret_cast<const uint64_t*>(ph + 16);
        s.filesz = *reinterpret_cast<const uint64_t*>(ph + 32);
        s.memsz = *reinterpret_cast<const uint64_t*>(ph + 40);
        loadSegments_.push_back(s);
        const uint64_t flags = *reinterpret_cast<const uint64_t*>(ph + 4);
        if ((flags & 5) == 5 && text_.off == 0) { // R+X = .text
            text_.off = s.off;
            text_.vaddr = s.vaddr;
            text_.filesz = s.filesz;
        }
    }
    if (loadSegments_.empty() || text_.off == 0) { *error = "elf-invalid"; return false; }

    // Section headers: prefer .symtab (SHT_SYMTAB=2), fall back to .dynsym (11).
    const uint64_t shoff = *reinterpret_cast<const uint64_t*>(data_.data() + 40);
    const uint16_t shentsize = static_cast<uint16_t>(data_[58]) | (static_cast<uint16_t>(data_[59]) << 8);
    const uint16_t shnum = static_cast<uint16_t>(data_[60]) | (static_cast<uint16_t>(data_[61]) << 8);
    if (shoff && shentsize >= 64 && shnum > 0 &&
        shoff + static_cast<uint64_t>(shnum) * shentsize <= size_) {
        auto loadSymtab = [&](uint64_t symOff, uint64_t symCnt, uint16_t strLink) {
            if (strLink >= shnum) return;
            const uint8_t* strSh = data_.data() + shoff + static_cast<size_t>(strLink) * shentsize;
            const uint64_t strOff = *reinterpret_cast<const uint64_t*>(strSh + 24);
            const uint64_t strSize = *reinterpret_cast<const uint64_t*>(strSh + 32);
            if (strOff >= size_ || strOff + strSize > size_) return;
            const char* strtab = reinterpret_cast<const char*>(data_.data() + strOff);
            if (symOff + symCnt * 24 > size_) return;
            for (uint64_t j = 0; j < symCnt; ++j) {
                const uint8_t* sy = data_.data() + symOff + j * 24;
                Sym s;
                s.name = *reinterpret_cast<const uint32_t*>(sy);
                s.info = *reinterpret_cast<const uint8_t*>(sy + 4);
                s.shndx = *reinterpret_cast<const uint16_t*>(sy + 6);
                s.value = *reinterpret_cast<const uint64_t*>(sy + 8);
                s.size = *reinterpret_cast<const uint64_t*>(sy + 16);
                if (s.name < strSize) s.nameStr = strtab + s.name;
                if (s.info != 0 && s.shndx != 0 && s.value != 0) symbols_.push_back(std::move(s));
            }
        };
        for (uint16_t i = 0; i < shnum; ++i) {
            const uint8_t* sh = data_.data() + shoff + static_cast<size_t>(i) * shentsize;
            // sh_type 是 4 字节字段，按 8 字节读会把 sh_flags 并进来导致比较恒假
            //（与 locate.cpp findWriteGotOffset 同型修复）
            const uint32_t type = *reinterpret_cast<const uint32_t*>(sh + 4);
            if (type != 2) continue;
            const uint64_t off = *reinterpret_cast<const uint64_t*>(sh + 24);
            const uint64_t cnt = *reinterpret_cast<const uint64_t*>(sh + 32);
            const uint16_t link = *reinterpret_cast<const uint16_t*>(sh + 40);
            loadSymtab(off, cnt, link);
            break;
        }
        if (symbols_.empty()) {
            for (uint16_t i = 0; i < shnum; ++i) {
                const uint8_t* sh = data_.data() + shoff + static_cast<size_t>(i) * shentsize;
                const uint32_t type = *reinterpret_cast<const uint32_t*>(sh + 4);
                if (type != 11) continue;
                const uint64_t off = *reinterpret_cast<const uint64_t*>(sh + 24);
                const uint64_t cnt = *reinterpret_cast<const uint64_t*>(sh + 32);
                const uint16_t link = *reinterpret_cast<const uint16_t*>(sh + 40);
                loadSymtab(off, cnt, link);
                break;
            }
        }
    }
    return true;
}

bool ElfImage::vaddr_to_off(uint64_t vaddr, uint64_t* off) const {
    for (const auto& s : loadSegments_) {
        if (vaddr >= s.vaddr && vaddr < s.vaddr + s.filesz) {
            *off = s.off + (vaddr - s.vaddr);
            return true;
        }
    }
    return false;
}

uint64_t ElfImage::off_to_vaddr(uint64_t off) const {
    for (const auto& s : loadSegments_) {
        if (off >= s.off && off < s.off + s.filesz) {
            return s.vaddr + (off - s.off);
        }
    }
    return 0;
}

std::vector<uint64_t> ElfImage::find_bytes(const void* pat, size_t len) const {
    std::vector<uint64_t> out;
    if (len == 0 || len > size_) return out;
    const auto* p = reinterpret_cast<const uint8_t*>(pat);
    const auto* data = data_.data();
    for (uint64_t i = 0; i + len <= size_; ++i) {
        if (memcmp(data + i, p, len) == 0) out.push_back(i);
    }
    return out;
}

uint64_t ElfImage::find_cstr(const std::string& s) const {
    if (s.empty() || s.size() >= size_) return 0;
    const auto* data = data_.data();
    const size_t n = s.size();
    // 终结符 data[i+n] 也要在文件范围内：循环上界用 i + n < size_（此前允许读到 data[size_]）
    for (uint64_t i = 0; i + n < size_; ++i) {
        if (memcmp(data + i, s.data(), n) == 0 && data[i + n] == 0) return i;
    }
    return 0;
}

bool ElfImage::read_u32(uint64_t off, uint32_t* out) const {
    if (off + 4 > size_) return false;
    *out = *reinterpret_cast<const uint32_t*>(data_.data() + off);
    return true;
}

bool ElfImage::read_u64(uint64_t off, uint64_t* out) const {
    if (off + 8 > size_) return false;
    *out = *reinterpret_cast<const uint64_t*>(data_.data() + off);
    return true;
}

uint64_t ElfImage::find_symbol(const std::string& mangled) const {
    for (const auto& s : symbols_) {
        if (s.nameStr == mangled) return s.value;
    }
    return 0;
}

std::vector<uint64_t> decode_branches(const ElfImage& img, uint64_t funcVaddr, uint64_t funcSize) {
    std::vector<uint64_t> out;
    uint64_t off;
    if (!img.vaddr_to_off(funcVaddr, &off)) return out;
    const uint64_t limit = std::min<uint64_t>(funcSize, img.size() - off);
    for (uint64_t i = 0; i + 4 <= limit; i += 4) {
        const uint32_t ins = *reinterpret_cast<const uint32_t*>(img.data() + off + i);
        if ((ins >> 26) == 0x25) { // BL immediate（B 是 0x05，此处只匹配 BL）
            const int32_t imm26 = static_cast<int32_t>(ins & 0x03ffffffu);
            const uint64_t target = funcVaddr + i +
                (static_cast<int64_t>(imm26 << 6) >> 6) * 4;
            out.push_back(target);
        }
    }
    return out;
}

} // namespace locaccel
