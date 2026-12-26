/* Minimal AArch64 firmware for QEMU's virt machine. */
.text
.global _start
_start:
    mov x2, #0x09000000
    adr x3, message
next:
    ldrb w4, [x3], #1
    cbz w4, done
    str w4, [x2]
    b next
done:
    mov x0, #0x20
    adr x1, exit_status
    hlt #0xf000
    b .
message:
    .asciz "KURUMI_TCG_OK\n"
.balign 8
exit_status:
    .quad 0x20026, 0
