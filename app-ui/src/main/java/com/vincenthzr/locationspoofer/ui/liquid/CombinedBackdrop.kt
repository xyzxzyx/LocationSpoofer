package com.vincenthzr.locationspoofer.ui.liquid

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Density
import top.yukonga.miuix.kmp.blur.Backdrop

/**
 * 按顺序叠加两层 [Backdrop] 的合成背景。
 *
 * ## 残差约定（offsetResidual）
 *
 * miuix-blur 的层背景实现（LayerBackdrop）在捕获时若发生降采样
 * （downscaleFactor > 1），会把"降采样取整造成的像素残差"
 * `R = p - df * roundToEven(p / df)`（p 为绘制节点在该层自身坐标系中的位置）
 * 写入它自己的 offsetResidualX/Y；而 DrawBackdropNode 绘制完成后只读取
 * **一个**统一的残差，对上采样后的合成结果做一次对齐平移
 * （translate(-residual)）。若把两个残差不同的层直接依次画进同一张合成层，
 * second 层会带着 `secondResidual - firstResidual` 的错位，且它写入的残差
 * 会被丢弃。
 *
 * 本类按层处理残差：
 *  1. 绘制 second 层之前，先按 `(firstResidual - secondResidual) / downscaleFactor`
 *     预平移补偿。该平移位于各层内部 `1/df` 缩放之外，经上采样 ×df 后恰好
 *     抵消两层的残差差，使两层在合成结果中对齐；
 *  2. 对外暴露的 offsetResidualX/Y 与补偿后的合成结果一致——即 first 层的
 *     残差（second 层已被拉齐到同一残差基准上）。
 *
 * 注意：second 的残差在绘制 first 之后、绘制 second 之前读取，读到的是
 * 上一帧的值。残差是上式的量化阶梯函数，只有布局跨过取整边界时才跳变，
 * 因此该一帧滞后仅在 downscaleFactor > 1 且层几何持续移动时产生亚像素级
 * 瞬态误差。当 downscaleFactor <= 1 时两层残差恒为 0，本类退化为直接依次
 * 绘制（当前唯一调用链 AndroidFloatingBottomBar 的 effects 仅 lens，df 恒为 1）。
 */
@Stable
class CombinedBackdrop(
    val first: Backdrop,
    val second: Backdrop,
) : Backdrop {

    override val isCoordinatesDependent: Boolean =
        first.isCoordinatesDependent || second.isCoordinatesDependent

    // 补偿后 second 层与 first 层共享同一残差基准，转发 first 即与合成结果一致。
    override val offsetResidualX: Float get() = first.offsetResidualX
    override val offsetResidualY: Float get() = first.offsetResidualY

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
        downscaleFactor: Int,
    ) {
        with(first) { drawBackdrop(density, coordinates, layerBlock, downscaleFactor) }

        // first 刚绘制完，其残差是本帧新值；second 的残差是上一帧值（见 KDoc）。
        // 平移发生在层内部 1/df 缩放之外，上采样 ×df 后贡献 df*delta，故除以 df。
        val residualScale = downscaleFactor.coerceAtLeast(1)
        val residualDeltaX = (first.offsetResidualX - second.offsetResidualX) / residualScale
        val residualDeltaY = (first.offsetResidualY - second.offsetResidualY) / residualScale
        if (residualDeltaX != 0f || residualDeltaY != 0f) {
            translate(residualDeltaX, residualDeltaY) {
                with(second) { drawBackdrop(density, coordinates, layerBlock, downscaleFactor) }
            }
        } else {
            with(second) { drawBackdrop(density, coordinates, layerBlock, downscaleFactor) }
        }
    }
}

@Composable
fun rememberCombinedBackdrop(first: Backdrop, second: Backdrop): Backdrop =
    remember(first, second) { CombinedBackdrop(first, second) }
