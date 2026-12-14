package io.github.rivasmario.opendashcam.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import io.github.rivasmario.opendashcam.cam.Protocol
import io.github.rivasmario.opendashcam.cam.ProtocolException
import io.github.rivasmario.opendashcam.cam.SectorIo

/**
 * SCSI Bulk-Only Transport over Android's USB host API.
 * Claims the mass-storage interface (forcing the kernel driver off it), then does
 * CBW -> data -> CSW exchanges on the bulk endpoints.
 */
class UsbBotIo private constructor(
    private val conn: UsbDeviceConnection,
    private val intf: UsbInterface,
    private val epOut: UsbEndpoint,
    private val epIn: UsbEndpoint,
) : SectorIo {

    private val csw = ByteArray(16)

    override fun read(lba: Int, dst: ByteArray, off: Int, len: Int): Int {
        require(off >= 0 && len > 0 && off + len <= dst.size)
        val total = Protocol.cbw(read = true, lba = lba, byteLen = len).let { cbw ->
            send(cbw)
            ((len + Protocol.SECTOR - 1) / Protocol.SECTOR) * Protocol.SECTOR
        }
        // Data phase may be longer than the caller wants (whole sectors); read into a scratch tail.
        val scratch = if (total == len) null else ByteArray(total)
        var got = 0
        while (got < total) {
            val n = if (scratch == null) {
                conn.bulkTransfer(epIn, dst, off + got, minOf(MAX_XFER, total - got), READ_TIMEOUT)
            } else {
                conn.bulkTransfer(epIn, scratch, got, minOf(MAX_XFER, total - got), READ_TIMEOUT)
            }
            if (n <= 0) throw ProtocolException("bulk IN failed at $got/$total")
            got += n
        }
        scratch?.copyInto(dst, off, 0, len)
        val residue = readCsw()
        return (total - residue).coerceAtMost(len).coerceAtLeast(0)
    }

    override fun write(lba: Int, src: ByteArray): Int {
        send(Protocol.cbw(read = false, lba = lba, byteLen = src.size))
        val total = ((src.size + Protocol.SECTOR - 1) / Protocol.SECTOR) * Protocol.SECTOR
        val data = if (total == src.size) src else src.copyOf(total)
        var sent = 0
        while (sent < total) {
            val n = conn.bulkTransfer(epOut, data, sent, minOf(MAX_XFER, total - sent), WRITE_TIMEOUT)
            if (n <= 0) throw ProtocolException("bulk OUT failed at $sent/$total")
            sent += n
        }
        val residue = readCsw()
        return (total - residue).coerceAtMost(src.size).coerceAtLeast(0)
    }

    override fun close() {
        runCatching { conn.releaseInterface(intf) }
        runCatching { conn.close() }
    }

    private fun send(cbw: ByteArray) {
        val n = conn.bulkTransfer(epOut, cbw, cbw.size, WRITE_TIMEOUT)
        if (n != cbw.size) throw ProtocolException("CBW not sent ($n)")
    }

    private fun readCsw(): Int {
        val n = conn.bulkTransfer(epIn, csw, csw.size, READ_TIMEOUT)
        return Protocol.cswResidue(csw, n)
    }

    companion object {
        const val VID = 0x1902
        val PIDS = setOf(0x3241, 0x3333)
        private const val MAX_XFER = 16 * 1024
        private const val READ_TIMEOUT = 10_000
        private const val WRITE_TIMEOUT = 1_000

        fun isDashcam(d: UsbDevice) = d.vendorId == VID && d.productId in PIDS

        fun findDashcam(usb: UsbManager): UsbDevice? = usb.deviceList.values.firstOrNull(::isDashcam)

        /** Opens the camera. The caller must already hold USB permission for [device]. */
        fun open(usb: UsbManager, device: UsbDevice): UsbBotIo {
            val intf = (0 until device.interfaceCount).map(device::getInterface)
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE }
                ?: device.getInterface(0)
            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) epIn = epIn ?: ep else epOut = epOut ?: ep
            }
            if (epIn == null || epOut == null) throw ProtocolException("no bulk endpoints")
            val conn = usb.openDevice(device) ?: throw ProtocolException("openDevice failed (permission?)")
            if (!conn.claimInterface(intf, true)) {
                conn.close(); throw ProtocolException("could not claim the camera interface")
            }
            // Clear any HALT state and reset DATA0/DATA1 toggles left behind by the kernel usb-storage driver.
            clearEndpointHalt(conn, epOut.address)
            clearEndpointHalt(conn, epIn.address)
            return UsbBotIo(conn, intf, epOut, epIn)
        }

        private fun clearEndpointHalt(conn: UsbDeviceConnection, endpointAddress: Int) {
            runCatching {
                conn.controlTransfer(
                    UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_STANDARD or 0x02, // recipient = endpoint
                    0x01, // CLEAR_FEATURE
                    0x00, // ENDPOINT_HALT
                    endpointAddress,
                    null,
                    0,
                    WRITE_TIMEOUT,
                )
            }
        }
    }
}
