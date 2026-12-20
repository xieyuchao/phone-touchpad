package com.workbuddy.phonetouchpad

/**
 * 蓝牙 HID 组合设备(鼠标+键盘+多媒体)报告描述符。
 *
 * 鼠标 (Report ID 1): [buttons(3bit+5pad), x, y, wheel]  共 4 字节
 * 键盘 (Report ID 2): [modifiers, reserved, k1..k6]      共 8 字节 (6 键无冲)
 * 多媒体 (Report ID 3): [usage lo, usage hi]             共 2 字节 (Consumer Control)
 *
 * 鼠标部分与真机验证过的开源实现(HidPeripheral)一致;
 * 键盘部分采用 HID 规范附录 E.10 标准 Boot Keyboard 布局。
 */
object HidDescriptor {

    const val MOUSE_REPORT_ID = 1
    const val KEYBOARD_REPORT_ID = 2
    const val CONSUMER_REPORT_ID = 3
    const val MOUSE_REPORT_SIZE = 4
    const val KEYBOARD_REPORT_SIZE = 8
    const val CONSUMER_REPORT_SIZE = 2

    val BYTES: ByteArray = byteArrayOf(
        // ================= Mouse =================
        0x05.toByte(), 0x01.toByte(),        // Usage Page (Generic Desktop)
        0x09.toByte(), 0x02.toByte(),        // Usage (Mouse)
        0xA1.toByte(), 0x01.toByte(),        // Collection (Application)
        0x09.toByte(), 0x01.toByte(),        //   Usage (Pointer)
        0xA1.toByte(), 0x00.toByte(),        //   Collection (Physical)
        0x85.toByte(), 0x01.toByte(),        //     Report ID (1)
        0x05.toByte(), 0x09.toByte(),        //     Usage Page (Buttons)
        0x19.toByte(), 0x01.toByte(),        //     Usage Minimum (1)
        0x29.toByte(), 0x03.toByte(),        //     Usage Maximum (3)
        0x15.toByte(), 0x00.toByte(),        //     Logical Minimum (0)
        0x25.toByte(), 0x01.toByte(),        //     Logical Maximum (1)
        0x95.toByte(), 0x03.toByte(),        //     Report Count (3)
        0x75.toByte(), 0x01.toByte(),        //     Report Size (1)
        0x81.toByte(), 0x02.toByte(),        //     Input (Data,Var,Abs)  3 键
        0x95.toByte(), 0x01.toByte(),        //     Report Count (1)
        0x75.toByte(), 0x05.toByte(),        //     Report Size (5)
        0x81.toByte(), 0x03.toByte(),        //     Input (Cnst)          5bit 填充
        0x05.toByte(), 0x01.toByte(),        //     Usage Page (Generic Desktop)
        0x09.toByte(), 0x30.toByte(),        //     Usage (X)
        0x09.toByte(), 0x31.toByte(),        //     Usage (Y)
        0x09.toByte(), 0x38.toByte(),        //     Usage (Wheel)
        0x15.toByte(), 0x81.toByte(),        //     Logical Minimum (-127)
        0x25.toByte(), 0x7F.toByte(),        //     Logical Maximum (127)
        0x75.toByte(), 0x08.toByte(),        //     Report Size (8)
        0x95.toByte(), 0x03.toByte(),        //     Report Count (3)
        0x81.toByte(), 0x06.toByte(),        //     Input (Data,Var,Rel)  x/y/wheel
        0xC0.toByte(),                       //   End Collection
        0xC0.toByte(),                       // End Collection

        // ================= Keyboard (6KRO) =================
        0x05.toByte(), 0x01.toByte(),        // Usage Page (Generic Desktop)
        0x09.toByte(), 0x06.toByte(),        // Usage (Keyboard)
        0xA1.toByte(), 0x01.toByte(),        // Collection (Application)
        0x85.toByte(), 0x02.toByte(),        //   Report ID (2)
        0x05.toByte(), 0x07.toByte(),        //   Usage Page (Key Codes)
        0x19.toByte(), 0xE0.toByte(),        //   Usage Minimum (224)
        0x29.toByte(), 0xE7.toByte(),        //   Usage Maximum (231)
        0x15.toByte(), 0x00.toByte(),        //   Logical Minimum (0)
        0x25.toByte(), 0x01.toByte(),        //   Logical Maximum (1)
        0x75.toByte(), 0x01.toByte(),        //   Report Size (1)
        0x95.toByte(), 0x08.toByte(),        //   Report Count (8)
        0x81.toByte(), 0x02.toByte(),        //   Input (Data,Var,Abs)   修饰键字节
        0x95.toByte(), 0x01.toByte(),        //   Report Count (1)
        0x75.toByte(), 0x08.toByte(),        //   Report Size (8)
        0x81.toByte(), 0x03.toByte(),        //   Input (Cnst)           保留字节
        0x95.toByte(), 0x06.toByte(),        //   Report Count (6)
        0x75.toByte(), 0x08.toByte(),        //   Report Size (8)
        0x15.toByte(), 0x00.toByte(),        //   Logical Minimum (0)
        0x25.toByte(), 0x65.toByte(),        //   Logical Maximum (101)
        0x05.toByte(), 0x07.toByte(),        //   Usage Page (Key Codes)
        0x19.toByte(), 0x00.toByte(),        //   Usage Minimum (0)
        0x29.toByte(), 0x65.toByte(),        //   Usage Maximum (101)
        0x81.toByte(), 0x00.toByte(),        //   Input (Data,Array)     6 个按键
        0x05.toByte(), 0x08.toByte(),        //   Usage Page (LEDs)
        0x95.toByte(), 0x05.toByte(),        //   Report Count (5)
        0x75.toByte(), 0x01.toByte(),        //   Report Size (1)
        0x19.toByte(), 0x01.toByte(),        //   Usage Minimum (1)
        0x29.toByte(), 0x05.toByte(),        //   Usage Maximum (5)
        0x91.toByte(), 0x02.toByte(),        //   Output (Data,Var,Abs)  5 个 LED
        0x95.toByte(), 0x01.toByte(),        //   Report Count (1)
        0x75.toByte(), 0x03.toByte(),        //   Report Size (3)
        0x91.toByte(), 0x03.toByte(),        //   Output (Cnst)          3bit 填充
        0xC0.toByte(),                       // End Collection

        // ================= Consumer Control (媒体/音量) =================
        0x05.toByte(), 0x0C.toByte(),        // Usage Page (Consumer)
        0x09.toByte(), 0x01.toByte(),        // Usage (Consumer Control)
        0xA1.toByte(), 0x01.toByte(),        // Collection (Application)
        0x85.toByte(), 0x03.toByte(),        //   Report ID (3)
        0x15.toByte(), 0x00.toByte(),        //   Logical Minimum (0)
        0x26.toByte(), 0x3C.toByte(), 0x02.toByte(), //   Logical Maximum (0x23C)
        0x19.toByte(), 0x00.toByte(),        //   Usage Minimum (0)
        0x2A.toByte(), 0x3C.toByte(), 0x02.toByte(), //   Usage Maximum (0x23C)
        0x75.toByte(), 0x10.toByte(),        //   Report Size (16)
        0x95.toByte(), 0x01.toByte(),        //   Report Count (1)
        0x81.toByte(), 0x00.toByte(),        //   Input (Data, Array)
        0xC0.toByte()                        // End Collection
    )
}
