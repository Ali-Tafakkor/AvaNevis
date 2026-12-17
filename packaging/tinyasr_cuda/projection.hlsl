// SPDX-License-Identifier: GPL-3.0-or-later
StructuredBuffer<float> input : register(t0);
StructuredBuffer<float> weights : register(t1);
RWStructuredBuffer<float> output : register(u0);
cbuffer Projection : register(b0) {
    uint rows;
    uint columns;
    uint width;
};

groupshared float a[16][16];
groupshared float w[16][17];

[numthreads(16, 16, 1)]
void project(uint3 group : SV_GroupID, uint3 lane : SV_GroupThreadID) {
    uint row = group.y * 16 + lane.y;
    uint column = group.x * 16 + lane.x;
    uint weight_row = group.x * 16 + lane.y;
    float sum = 0.0;
    for (uint base = 0; base < width; base += 16) {
        uint k = base + lane.x;
        a[lane.y][lane.x] = row < rows && k < width ? input[row * width + k] : 0.0;
        w[lane.y][lane.x] = weight_row < columns && k < width ? weights[weight_row * width + k] : 0.0;
        GroupMemoryBarrierWithGroupSync();
        [unroll]
        for (uint i = 0; i < 16; ++i) {
            sum = mad(a[lane.y][i], w[lane.x][i], sum);
        }
        GroupMemoryBarrierWithGroupSync();
    }
    if (row < rows && column < columns) {
        output[row * columns + column] = sum;
    }
}
