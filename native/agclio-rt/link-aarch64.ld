ENTRY(_start)

PHDRS
{
    rx PT_LOAD FLAGS(5); /* PF_R | PF_X */
    rw PT_LOAD FLAGS(6); /* PF_R | PF_W */
}

SECTIONS
{
    /* Link at 0x70000000 (1.75 GiB) to avoid colliding with non-PIE guest ELFs at 0x400000
       while remaining safely inside 36/39/48-bit AArch64 user VA spaces. */
    . = 0x70000000 + SIZEOF_HEADERS;

    .text : {
        KEEP(*(.text._start))
        *(.text .text.*)
    } :rx

    /* Dedicated SIGSYS hot section — input name `.sigsys.text` cannot be swallowed by `.text.*` */
    .text.sigsys : ALIGN(16) {
        __sigsys_start = .;
        KEEP(*(.sigsys.text .sigsys.text.*))
        __sigsys_end = .;
    } :rx

    .rodata : ALIGN(16) {
        *(.rodata .rodata.*)
    } :rx

    /* Enforce 16 KiB (0x4000) page separation for Android 15+/17 16 KB devices */
    . = ALIGN(0x4000);

    .data : {
        *(.data .data.*)
    } :rw

    .bss : ALIGN(16) {
        __bss_start = .;
        *(.bss .bss.*)
        *(COMMON)
        __bss_end = .;
    } :rw

    /DISCARD/ : {
        *(.eh_frame*)
        *(.note.gnu.build-id*)
        *(.comment*)
        *(.ARM.exidx*)
        *(.ARM.extab*)
    }
}
