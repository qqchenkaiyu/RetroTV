#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
构建 testroms/test.gba —— 自制的最小 GBA 测试 ROM（纯 homebrew，无版权内容）。

行为（GBA 模式 3，240x160，16 位直接写 VRAM 0x06000000）：
  循环读取 KEYINPUT(0x04000130，低电平有效)，每轮整屏填充一种颜色：
    按住 A      (bit0) -> 绿 0x03E0
    按住 B      (bit1) -> 蓝 0x7C00
    按住 START  (bit3) -> 白 0x7FFF
    按住 SELECT (bit2) -> 黄 0x03FF
    无按键            -> 红 0x001F
  优先级：A > B > START > SELECT。

实现方式：纯 Python 手写 ARMv4T（ARM7TDMI）机器码，不依赖任何外部工具链。
用法：python build_testrom.py [输出路径]   （默认输出 ../testroms/test.gba）
"""
import os
import struct
import sys

BASE = 0x08000000          # ROM 在 GBA 地址空间的映射起点
CODE_OFF = 0xC0            # 代码起始偏移（头部之后）
ROM_SIZE = 32 * 1024       # 输出 32KB

# ---- 硬件寄存器 / 常量 ----
ADDR_DISPCNT = 0x04000000
ADDR_KEYINPUT = 0x04000130
ADDR_VRAM = 0x06000000
DISPCNT_MODE3_BG2 = 0x0403     # 模式 3 | BG2 使能(bit10)
PIXELS = 240 * 160             # 38400 像素
WORDS = PIXELS // 2            # 19200 个 32 位字（每字两个像素）
COL_RED = 0x001F
COL_GREEN = 0x03E0
COL_BLUE = 0x7C00
COL_WHITE = 0x7FFF
COL_YELLOW = 0x03FF


# ---------------------------------------------------------------------------
# 极简 ARMv4T 汇编器
# ---------------------------------------------------------------------------
class Assembler:
    def __init__(self, origin):
        self.origin = origin
        self.pc = origin
        self.code = []      # 每项: [word_or_None, fixup_or_None]
        self.labels = {}
        self.literals = []  # 按首次引用顺序排列的字面量 label
        self.pool = {}      # label -> 字面量地址

    def label(self, name):
        self.labels[name] = self.pc

    def literal(self, name, value):
        """声明一个字面量常量（放入代码后的文字池）。"""
        self.literals.append((name, value & 0xFFFFFFFF))

    def emit(self, word):
        self.code.append([word, None])
        self.pc += 4

    def ldr_lit(self, rd, lit_label):
        """LDR Rd, [PC, #imm] -> 加载文字池中的 32 位常量。"""
        pc = self.pc
        self.code.append([None, ('ldr_lit', rd, pc, lit_label)])
        self.pc += 4

    def b(self, label, cond=0xE):
        pc = self.pc
        self.code.append([None, ('b', cond, pc, label)])
        self.pc += 4

    def finalize(self):
        # 文字池紧跟代码（4 字节对齐），按引用顺序排列
        while self.pc % 4:
            self.emit(0)
        for name, value in self.literals:
            self.pool[name] = self.pc
            self.emit(value)
        words = []
        for word, fixup in self.code:
            if fixup is None:
                words.append(word)
                continue
            kind = fixup[0]
            if kind == 'ldr_lit':
                _, rd, pc, lit_label = fixup
                imm = self.pool[lit_label] - (pc + 8)
                assert 0 <= imm < 4096, 'literal out of range: %s' % lit_label
                # cond=1110, 01, I=0, P=1, U=1, B=0, W=0, L=1, Rn=1111
                words.append(0xE59F0000 | (rd << 12) | imm)
            elif kind == 'b':
                _, cond, pc, label = fixup
                delta = self.labels[label] - (pc + 8)
                assert delta % 4 == 0
                imm24 = (delta >> 2) & 0xFFFFFF
                words.append((cond << 28) | 0x0A000000 | imm24)
            else:
                raise ValueError(kind)
        return words


def enc_tst_imm(rn, imm):
    """TST Rn, #imm（8 位立即数，不旋转）。"""
    assert 0 <= imm <= 0xFF
    return 0xE3100000 | (rn << 16) | imm


def enc_mov_reg(rd, rm, cond=0xE):
    """MOV Rd, Rm。"""
    return (cond << 28) | 0x01A00000 | (rd << 12) | rm


def enc_orr_lsl_imm(rd, rn, rm, shift):
    """ORR Rd, Rn, Rm, LSL #shift。"""
    return 0xE1800000 | (rn << 16) | (rd << 12) | (shift << 7) | rm


def enc_strh_imm(rd, rn, imm=0):
    """STRH Rd, [Rn, #imm]。"""
    assert 0 <= imm <= 0xFF
    return 0xE1C000B0 | (rn << 16) | (rd << 12) | ((imm & 0xF0) << 4) | (imm & 0x0F)


def enc_ldrh_imm(rd, rn, imm=0):
    """LDRH Rd, [Rn, #imm]。"""
    assert 0 <= imm <= 0xFF
    return 0xE1D000B0 | (rn << 16) | (rd << 12) | ((imm & 0xF0) << 4) | (imm & 0x0F)


def enc_str_post(rd, rn, imm=4):
    """STR Rd, [Rn], #imm（后变址）。"""
    assert 0 <= imm <= 0xFFF
    return 0xE4800000 | (rn << 16) | (rd << 12) | imm


def enc_subs_imm(rd, rn, imm):
    """SUBS Rd, Rn, #imm。"""
    assert 0 <= imm <= 0xFFF
    return 0xE2500000 | (rn << 16) | (rd << 12) | imm


def build_code():
    a = Assembler(BASE + CODE_OFF)

    # 寄存器分配：
    #   r4=DISPCNT  r5=KEYINPUT  r6=VRAM  r7=字数  r8=红 r9=绿 r10=蓝 r11=白 r12=黄
    #   r0=临时(按键值)  r1=颜色/填充字  r2=写指针  r3=计数器
    a.literal('DISPCNT', ADDR_DISPCNT)
    a.literal('DISPCNT_VAL', DISPCNT_MODE3_BG2)
    a.literal('KEYINPUT', ADDR_KEYINPUT)
    a.literal('VRAM', ADDR_VRAM)
    a.literal('WORDS', WORDS)
    a.literal('COL_RED', COL_RED)
    a.literal('COL_GREEN', COL_GREEN)
    a.literal('COL_BLUE', COL_BLUE)
    a.literal('COL_WHITE', COL_WHITE)
    a.literal('COL_YELLOW', COL_YELLOW)

    a.ldr_lit(4, 'DISPCNT')
    a.ldr_lit(0, 'DISPCNT_VAL')
    a.emit(enc_strh_imm(0, 4))            # DISPCNT = 0x0403（模式 3 + BG2）
    a.ldr_lit(5, 'KEYINPUT')
    a.ldr_lit(6, 'VRAM')
    a.ldr_lit(7, 'WORDS')
    a.ldr_lit(8, 'COL_RED')
    a.ldr_lit(9, 'COL_GREEN')
    a.ldr_lit(10, 'COL_BLUE')
    a.ldr_lit(11, 'COL_WHITE')
    a.ldr_lit(12, 'COL_YELLOW')

    a.label('loop')
    a.emit(enc_ldrh_imm(0, 5))            # r0 = KEYINPUT
    # A(bit0) -> 绿
    a.emit(enc_tst_imm(0, 1 << 0))
    a.emit(enc_mov_reg(1, 9, cond=0x0))   # MOVEQ r1, r9
    a.b('fill', cond=0x0)                 # BEQ fill
    # B(bit1) -> 蓝
    a.emit(enc_tst_imm(0, 1 << 1))
    a.emit(enc_mov_reg(1, 10, cond=0x0))
    a.b('fill', cond=0x0)
    # START(bit3) -> 白
    a.emit(enc_tst_imm(0, 1 << 3))
    a.emit(enc_mov_reg(1, 11, cond=0x0))
    a.b('fill', cond=0x0)
    # SELECT(bit2) -> 黄
    a.emit(enc_tst_imm(0, 1 << 2))
    a.emit(enc_mov_reg(1, 12, cond=0x0))
    a.b('fill', cond=0x0)
    # 否则红
    a.emit(enc_mov_reg(1, 8))

    a.label('fill')
    a.emit(enc_orr_lsl_imm(1, 1, 1, 16))  # r1 = 颜色 | (颜色 << 16)
    a.emit(enc_mov_reg(2, 6))             # r2 = VRAM 写指针
    a.emit(enc_mov_reg(3, 7))             # r3 = 字数
    a.label('fill_loop')
    a.emit(enc_str_post(1, 2, 4))         # STR r1, [r2], #4
    a.emit(enc_subs_imm(3, 3, 1))         # SUBS r3, r3, #1
    a.b('fill_loop', cond=0x1)            # BNE fill_loop
    a.b('loop')                           # 无限循环

    return a.finalize()


def build_header():
    """GBA 卡带头（0xC0 字节）。"""
    h = bytearray(0xC0)
    # 0x00: B 0x080000C0
    h[0:4] = struct.pack('<I', 0xEA000000 | (((CODE_OFF - 8) >> 2) & 0xFFFFFF))
    # 0x04..0x9F: 任天堂 Logo —— 自制 ROM 留空为 0（mGBA 的 HLE BIOS 不校验 logo；
    #             真实 BIOS 或校验 logo 的模拟器会拒绝启动，属预期）
    # 0xA0..0xAB: 游戏标题（12 字节）
    title = b'RETROTVTEST\x00'
    assert len(title) == 12
    h[0xA0:0xAC] = title
    h[0xAC:0xB0] = b'RTVT'   # 游戏代码
    h[0xB0:0xB2] = b'RT'     # 厂商代码
    h[0xB2] = 0x96           # 固定值
    h[0xB3] = 0x00           # 主机类型
    h[0xB4] = 0x00           # 设备类型
    # 0xB5..0xBB 保留 = 0；0xBC 软件版本 = 0
    # 0xBD: 头部补码校验 chk = (-(0x19 + sum(0xA0..0xBC))) & 0xFF
    h[0xBD] = (-(0x19 + sum(h[0xA0:0xBD]))) & 0xFF
    return bytes(h)


def build_rom():
    header = build_header()
    code = build_code()
    code_bytes = b''.join(struct.pack('<I', w) for w in code)
    rom = bytearray(header) + code_bytes
    assert len(rom) <= ROM_SIZE, 'ROM 超过 %d 字节' % ROM_SIZE
    rom += b'\xFF' * (ROM_SIZE - len(rom))   # 以 0xFF 填充到 32KB
    return bytes(rom)


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    out = sys.argv[1] if len(sys.argv) > 1 else os.path.join(here, '..', 'testroms', 'test.gba')
    out = os.path.normpath(out)
    rom = build_rom()
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, 'wb') as f:
        f.write(rom)
    print('wrote %s (%d bytes)' % (out, len(rom)))
    print('entry B @0x00 = 0x%08X, check @0xBD = 0x%02X, 0xB2 = 0x%02X' % (
        struct.unpack('<I', rom[0:4])[0], rom[0xBD], rom[0xB2]))


if __name__ == '__main__':
    main()
