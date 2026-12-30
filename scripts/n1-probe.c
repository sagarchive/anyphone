// scripts/n1-probe.c
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
// Asks macOS once whether an ordinary program may open the N1's Bluetooth driver. Sends nothing to it
// and closes at once if it may. cc -Wall -Wextra -Werror -framework IOKit -framework CoreFoundation
#include <IOKit/IOKitLib.h>
#include <mach/mach_error.h>
#include <stdio.h>

int main(void) {
    io_service_t s = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceNameMatching("AppleCentauriBeta"));
    if (!s) s = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceNameMatching("CentauriBeta"));
    if (!s) return puts("no N1 Bluetooth driver on this Mac"), 2;
    io_connect_t c = IO_OBJECT_NULL;
    kern_return_t r = IOServiceOpen(s, mach_task_self(), 0, &c);
    printf("open: 0x%08x %s\n", (unsigned)r, mach_error_string(r));
    if (r == KERN_SUCCESS) IOServiceClose(c);
    IOObjectRelease(s);
    return r == KERN_SUCCESS ? 0 : 1;
}
