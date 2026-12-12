import io.github.deepshawn.usb.block.DiskImage
import io.github.deepshawn.usb.partition.inspect
import io.github.deepshawn.usb.partition.signature
import io.github.deepshawn.usb.vfs.*
import java.io.File

fun main(args: Array<String>) {
    require(args.size in 1..3) { "用法：镜像文件 [扇区字节数] [卷内绝对路径]" }
    DiskImage.open(File(args.first()), args.getOrNull(1)?.toInt() ?: 512).use { disk ->
        val layout = inspect(disk)
        println("${layout.table}  ${disk.size} B  ${disk.sectorSize} B/sector")
        for ((i, part) in layout.partitions.withIndex()) {
            val view = part.open(disk)
            val hint = signature(view)
            println("#${i + 1}  LBA ${part.start}  ${view.size} B  ${hint ?: "未知"}  ${part.name}")
            if (args.size == 3) {
                val volume = openVolume(view, hint) ?: continue
                val entry = volume.stat(VolumePath.parse(args[2]))
                if (entry.directory) {
                    volume.list(entry.path).forEach { println("${if (it.directory) "DIR" else it.size}\t${it.name}") }
                } else println("SHA-256  ${volume.transfer(entry)}")
            }
        }
    }
}
