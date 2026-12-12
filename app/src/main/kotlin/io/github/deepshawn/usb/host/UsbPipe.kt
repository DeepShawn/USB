package io.github.deepshawn.usb.host

import android.hardware.usb.*
import io.github.deepshawn.usb.scsi.BulkPipe
import io.github.deepshawn.usb.scsi.TransportError

private const val TIMEOUT_MS = 3000

internal val UsbDevice.storageInterfaces: List<UsbInterface>
    get() = (0 until interfaceCount).map { getInterface(it) }.filter {
        it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE && it.alternateSetting == 0
    }

internal val UsbInterface.isBot get() = interfaceSubclass == 6 && interfaceProtocol == 0x50

internal class UsbPipe private constructor(
    private val connection: UsbDeviceConnection,
    private val intf: UsbInterface,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
) : BulkPipe {
    override fun maxLun(): Int {
        val buffer = ByteArray(1)
        // The BOT specification permits a STALL on GET_MAX_LUN for a single LUN.
        return when (connection.controlTransfer(0xa1, 0xfe, 0, intf.id, buffer, 1, TIMEOUT_MS)) {
            1 -> buffer[0].toInt() and 255
            -1 -> 0 // Android does not expose errno. INQUIRY must still succeed.
            else -> throw TransportError("GET_MAX_LUN 返回长度异常")
        }
    }

    override fun sendCommand(wrapper: ByteArray) =
        connection.bulkTransfer(output, wrapper, wrapper.size, TIMEOUT_MS)

    override fun send(bytes: ByteArray, offset: Int, length: Int) =
        connection.bulkTransfer(output, bytes, offset, length, TIMEOUT_MS)

    override fun receive(bytes: ByteArray, offset: Int, length: Int) =
        connection.bulkTransfer(input, bytes, offset, length, TIMEOUT_MS)

    override fun resetRecovery() {
        fun control(type: Int, request: Int, index: Int) {
            if (connection.controlTransfer(type, request, 0, index, null, 0, TIMEOUT_MS) != 0) {
                throw TransportError("BOT 复位失败，请重新连接设备")
            }
        }
        control(0x21, 0xff, intf.id)
        control(0x02, 1, input.address)
        control(0x02, 1, output.address)
    }

    override fun close() {
        try {
            if (!connection.releaseInterface(intf)) throw TransportError("释放接口失败或设备已断开")
        } finally {
            connection.close()
        }
    }

    companion object {
        fun open(manager: UsbManager, device: UsbDevice, intf: UsbInterface): UsbPipe {
            require(intf.isBot && intf.alternateSetting == 0)
            if (!manager.hasPermission(device)) throw SecurityException("没有 USB 访问权限")
            fun bulk(direction: Int) = (0 until intf.endpointCount).map { intf.getEndpoint(it) }.singleOrNull {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == direction
            } ?: throw TransportError("缺少唯一的批量传输端点")
            val input = bulk(UsbConstants.USB_DIR_IN)
            val output = bulk(UsbConstants.USB_DIR_OUT)
            val connection = manager.openDevice(device) ?: throw TransportError("无法打开设备")
            try {
                // Never detach a kernel driver, even for a read-only session.
                if (!connection.claimInterface(intf, false)) {
                    throw TransportError("接口被占用，请通过系统文件选择器访问")
                }
                return UsbPipe(connection, intf, input, output)
            } catch (error: Throwable) {
                connection.close()
                throw error
            }
        }
    }
}
