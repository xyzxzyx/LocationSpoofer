// Target location for locaccel.
//
// Strategy (derived from empirical analysis of a ColorOS 16 / API 36
// libsensorservice.so; designed to be ROM-tolerant):
//   1. sendEvents is found by prologue+shape pattern (paciasp, sub sp #0x140,
//      mutex at conn+0xe8, 0x68-stride event loops) anchored on the PLT stub
//      of SensorEventQueue::write. If .symtab/.dynsym carries the symbol,
//      that wins.
//   2. The SensorEventQueue::write PLT stub address is located by scanning for
//      the adrp+ldr pair that computes the GOT slot vaddr (found via the
//      R_AARCH64_JUMP_SLOT relocation); the resolved GOT value at runtime gives
//      the actual function address.
//   3. The connection uid offset is NOT statically derivable on every ROM
//      (RTTI may be stripped); it is probed at runtime in hooks.cpp: the first
//      flushed connections include the system_server one (uid=1000, created by
//      our own heartbeat registration), and the offset whose value is 1000 wins.
#include "locaccel.h"
#include "elf64.h"

#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

namespace locaccel {

namespace {

constexpr const char* kLibraryPath = "/system/lib64/libsensorservice.so";
constexpr const char* kWriteMangled =
    "_ZN7android16SensorEventQueue5writeERKNS_2spINS_7BitTubeEEEPK12ASensorEventm";
constexpr const char* kSendEventsMangled =
    "_ZN7android13SensorService21SensorEventConnection10sendEventsEPK19sensors_event_tm"
    "mPKNS_2wpIKS2_EE";
constexpr uint32_t kRJumpSlot = 102;
constexpr uint32_t kRGlobDat = 1026;

uint32_t readU32(const uint8_t* p) {
    uint32_t v;
    memcpy(&v, p, 4);
    return v;
}

struct SectionHeaders {
    uint64_t shoff = 0;
    uint16_t shentsize = 0;
    uint16_t shnum = 0;
};

SectionHeaders parseShdr(const uint8_t* data, uint64_t size) {
    SectionHeaders h;
    if (size < 64) return h;
    h.shoff = *reinterpret_cast<const uint64_t*>(data + 40);
    h.shentsize = static_cast<uint16_t>(data[58]) | (static_cast<uint16_t>(data[59]) << 8);
    h.shnum = static_cast<uint16_t>(data[60]) | (static_cast<uint16_t>(data[61]) << 8);
    if (!h.shoff || h.shentsize < 64 || h.shnum > 65535) h.shnum = 0;
    return h;
}

// Find the GOT slot vaddr for the write symbol's JUMP_SLOT relocation.
bool findWriteGotOffset(const ElfImage& img, uint64_t* gotOffOut, std::string* error) {
    const uint8_t* data = img.data();
    const SectionHeaders sh = parseShdr(data, img.size());
    if (sh.shnum == 0) {
        *error = "reloc-table-missing";
        return false;
    }
    for (uint16_t i = 0; i < sh.shnum; ++i) {
        const uint8_t* sec = data + sh.shoff + static_cast<size_t>(i) * sh.shentsize;
        // sh_type 是 4 字节字段：按 8 字节读会把 sh_flags 高位并进来（.rela.dyn 实测
        // 读出 0x0000000200000004），与 SHT_RELA(4) 的比较恒假，所有重定位段都会被跳过
        const uint32_t type = readU32(sec + 4);
        if (type != 4) continue; // SHT_RELA only on arm64
        const uint64_t off = *reinterpret_cast<const uint64_t*>(sec + 24);
        const uint64_t cnt = *reinterpret_cast<const uint64_t*>(sec + 32);
        const uint32_t link = readU32(sec + 40);
        if (link >= sh.shnum) continue;
        // 重定位数组 / 符号表边界校验：段头字段不可信时不得越过文件末尾
        if (off > img.size() || cnt > (img.size() - off) / 24) continue;
        const uint8_t* symSh = data + sh.shoff + static_cast<size_t>(link) * sh.shentsize;
        const uint64_t symOff = *reinterpret_cast<const uint64_t*>(symSh + 24);
        const uint64_t symCnt = *reinterpret_cast<const uint64_t*>(symSh + 32);
        if (symOff > img.size() || symCnt > (img.size() - symOff) / 24) continue;
        // sh_link 是"关联段索引"不是文件偏移：须经 目标段头 → sh_offset 两跳解析。
        // 此前直接把 sh_link|sh_info 的 8 字节读数当 strtab 偏移（≈0x100000008），
        // strtab 指向文件外约 4GB 处，strcmp 即野指针解引用
        const uint32_t strLink = readU32(symSh + 40);
        if (strLink >= sh.shnum) continue;
        const uint8_t* strSh = data + sh.shoff + static_cast<size_t>(strLink) * sh.shentsize;
        const uint64_t strOff = *reinterpret_cast<const uint64_t*>(strSh + 24);
        const uint64_t strSize = *reinterpret_cast<const uint64_t*>(strSh + 32);
        if (strOff >= img.size() || strSize > img.size() - strOff) continue;
        const char* strtab = reinterpret_cast<const char*>(data + strOff);
        for (uint64_t j = 0; j < cnt; ++j) {
            const uint8_t* r = data + off + j * 24;
            // ELF64_Rela: r_offset(0..7), r_info(8..15)= {r_sym[63:32], r_type[31:0]}, r_addend(16..23)
            const uint32_t r_sym = readU32(r + 12);
            if (r_sym >= symCnt) continue;
            const uint8_t* sy = data + symOff + r_sym * 24;
            const uint32_t nameOff = *reinterpret_cast<const uint32_t*>(sy);
            if (nameOff >= strSize) continue;
            if (strcmp(strtab + nameOff, kWriteMangled) != 0) continue;
            const uint32_t r_type = readU32(r + 8);
            if (r_type != kRJumpSlot && r_type != kRGlobDat) continue;
            *gotOffOut = *reinterpret_cast<const uint64_t*>(r); // r_offset = GOT slot vaddr
            return true;
        }
    }
    *error = "write-reloc-missing";
    return false;
}

// Find the PLT stub for write: scan the executable range for the adrp+ldr pair
// that computes exactly the GOT slot vaddr. Returns the stub vaddr.
uint64_t findWriteStub(const ElfImage& img, uint64_t writeGot) {
    const uint8_t* data = img.data();
    const uint64_t page = writeGot & ~0xFFFUL;
    const uint32_t pageOff = static_cast<uint32_t>(writeGot - page);
    for (uint64_t i = img.textOff(); i + 8 <= img.size(); i += 4) {
        const uint32_t adrp = readU32(data + i);
        // adrp high byte ∈ {0x90,0xB0,0xD0,0xF0} (bits31..24 = 1,immlo,1,0,0,0,0)
        const uint8_t h = static_cast<uint8_t>(adrp >> 24);
        if (h != 0x90 && h != 0xB0 && h != 0xD0 && h != 0xF0) continue;
        const int32_t immlo = static_cast<int32_t>((adrp >> 29) & 0x3);
        const int32_t immhi = static_cast<int32_t>((adrp >> 5) & 0x7FFFF);
        const int32_t imm = static_cast<int32_t>((immhi << 2) | immlo);
        const uint64_t targetPage =
            (img.off_to_vaddr(i) & ~0xFFFUL) + (static_cast<int64_t>(imm) << 12);
        if (targetPage != page) continue;
        // look ahead for ldr xR, [xN, #pageOff] within 16 bytes
        // NOTE: 64-bit LDR/STR immediates are scaled by the register size (8):
        // the imm12 field holds offset/8 (empirically verified via clang
        // against the real library's PLT stubs).
        for (uint64_t k = i + 4; k < i + 16 && k + 4 <= img.size(); k += 4) {
            const uint32_t ldr = readU32(data + k);
            if ((ldr >> 24) != 0xF9) continue; // ldr x, unsigned offset
            const uint32_t off12 = (ldr >> 10) & 0xFFF;
            if ((off12 << 3) != pageOff) continue;
            return img.off_to_vaddr(i); // stub starts at the adrp
        }
    }
    return 0;
}

// add-immediate (64-bit): sf=1, op=00, 100010, sh, imm12[21:10], Rn[9:5], Rd[4:0]
constexpr uint32_t kAddImm64Base = 0x91000000;

bool isAddImm(uint32_t ins, uint32_t imm12, int rn, int rd) {
    return (ins & 0xFF000000) == kAddImm64Base &&
           ((ins >> 10) & 0xFFF) == imm12 && ((ins >> 5) & 0x1F) == rn &&
           (ins & 0x1F) == rd;
}

bool isAddStride104(uint32_t ins) {
    return (ins & 0xFF000000) == kAddImm64Base && ((ins >> 10) & 0xFFF) == 0x68;
}

// Verify a candidate function body contains:
//   - paciasp prologue (only the first 4 bytes — the exact sub-sp size varies
//     per build; do NOT match it)
//   - add x0, x0, #0xe8 (mutex base)
//   - at least one 0x68-stride add in the first 0x400 bytes
//   - a call into the write PLT stub
bool verifySendEventsShape(const ElfImage& img, uint64_t funcVaddr, uint64_t writeStub) {
    uint64_t off;
    if (!img.vaddr_to_off(funcVaddr, &off)) return false;
    const uint8_t* data = img.data();
    const uint64_t size = img.size();
    static const uint8_t prologue[] = {0x3f, 0x23, 0x03, 0xd5}; // paciasp
    if (off + 4 > size || memcmp(data + off, prologue, 4) != 0) return false;
    bool mutexLock = false, stride = false, writeCall = false;
    for (uint64_t j = 0; j < 0x400 && off + j + 4 <= size; j += 4) {
        const uint32_t ins = readU32(data + off + j);
        if (isAddImm(ins, 0xe8, 0, 0)) mutexLock = true;
        if (isAddStride104(ins)) stride = true;
        if ((ins >> 26) == 0x25) { // B/BL
            const int32_t imm = static_cast<int32_t>(ins & 0x03ffffffu);
            const uint64_t target = funcVaddr + j + (static_cast<int64_t>(imm << 6) >> 6) * 4;
            if (writeStub && target >= writeStub && target < writeStub + 0x40) writeCall = true;
        }
    }
    return mutexLock && stride && writeCall;
}

} // namespace

bool locate_targets(const char* libraryPath, HookTargets* out, std::string* error) {
    ElfImage img;
    if (!img.load(libraryPath, error)) return false;

    // 1. symbol-first
    uint64_t sendEventsVaddr = img.find_symbol(kSendEventsMangled);
    if (sendEventsVaddr == 0) {
        for (const auto& s : img.symbols()) {
            if (s.nameStr.find("SensorEventConnection") != std::string::npos &&
                s.nameStr.find("sendEvents") != std::string::npos) {
                sendEventsVaddr = s.value;
                break;
            }
        }
    }

    // 2. GOT + stub for write (needed for shape verification and direct calls)
    uint64_t writeGot = 0;
    if (!findWriteGotOffset(img, &writeGot, error)) {
        *error = "write-got: " + *error;
        return false;
    }
    const uint64_t writeStub = findWriteStub(img, writeGot);

    // 3. shape-based fallback — collect ALL candidates, then disambiguate:
    // small accessor wrappers also match the shape; sendEvents is the big
    // worker, so pick the largest span to the next candidate (or text end).
    if (sendEventsVaddr == 0) {
        const uint64_t textOff = img.textOff();
        const uint64_t textVaddr = img.textVaddr();
        const uint64_t textEnd = textVaddr + img.textSize();
        const uint8_t* data = img.data();
        static const uint8_t prologue[] = {0x3f, 0x23, 0x03, 0xd5}; // paciasp
        std::vector<uint64_t> candidates;
        for (uint64_t i = textOff; i + 0x400 <= img.size(); i += 4) {
            if (memcmp(data + i, prologue, sizeof(prologue)) != 0) continue;
            const uint64_t vaddr = img.off_to_vaddr(i);
            if (vaddr < textVaddr) continue;
            if (verifySendEventsShape(img, vaddr, writeStub)) {
                candidates.push_back(vaddr);
            }
        }
        if (!candidates.empty()) {
            std::sort(candidates.begin(), candidates.end());
            uint64_t best = candidates[0];
            uint64_t bestSpan = 0;
            for (size_t k = 0; k < candidates.size(); ++k) {
                const uint64_t next =
                    k + 1 < candidates.size() ? candidates[k + 1] : textEnd;
                const uint64_t span = next - candidates[k];
                if (span > bestSpan) { bestSpan = span; best = candidates[k]; }
            }
            sendEventsVaddr = best;
        }
    }

    if (sendEventsVaddr == 0) {
        *error = "send-shape-miss";
        return false;
    }

    uint64_t off = 0;
    if (!img.vaddr_to_off(sendEventsVaddr, &off)) {
        *error = "send-vaddr-unmapped";
        return false;
    }

    out->sendEvents = reinterpret_cast<void*>(sendEventsVaddr);
    out->sendEventsFileOffset = static_cast<long>(off);
    out->writeStubOffset = writeStub;
    out->uidOffset = 0; // probed at runtime
    return true;
}

} // namespace locaccel
