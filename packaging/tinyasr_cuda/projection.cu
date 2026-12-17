// SPDX-License-Identifier: GPL-3.0-or-later
// Row-major input A[M,K], transposed weights W[N,K], output C[M,N].
extern "C" __global__ void project(
    const float* input, const float* weights, float* output,
    unsigned rows, unsigned columns, unsigned width
) {
    constexpr unsigned tile = 16;
    __shared__ float a[tile][tile];
    __shared__ float w[tile][tile + 1];
    const unsigned x = threadIdx.x;
    const unsigned y = threadIdx.y;
    const unsigned row = blockIdx.y * tile + y;
    const unsigned column = blockIdx.x * tile + x;
    const unsigned weight_row = blockIdx.x * tile + y;
    float sum = 0.0f;
    for (unsigned base = 0; base < width; base += tile) {
        const unsigned k = base + x;
        a[y][x] = row < rows && k < width ? input[row * width + k] : 0.0f;
        w[y][x] = weight_row < columns && k < width ? weights[weight_row * width + k] : 0.0f;
        __syncthreads();
        #pragma unroll
        for (unsigned i = 0; i < tile; ++i) {
            sum = __fmaf_rn(a[y][i], w[x][i], sum);
        }
        __syncthreads();
    }
    if (row < rows && column < columns) {
        output[row * columns + column] = sum;
    }
}
