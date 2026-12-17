"""Shared callback and startup checks for TinyASR GPU encoders."""

import ctypes as C
import time


class GpuError(RuntimeError):
    def __init__(self, message, *, reason="gpu_error", status=None):
        super().__init__(message)
        self.reason = reason
        self.status = status


PROJECTION = C.CFUNCTYPE(C.c_int, C.c_size_t, C.c_void_p, C.c_void_p, C.c_void_p,
                        C.c_uint, C.c_uint, C.c_uint)


class GpuProjection:
    def __init__(self):
        self.weights = {}
        self.failure = None
        self.launches = 0
        self.projection_ns = 0
        self.transfer_bytes = 0
        self.adapter = {}
        self.driver = {}
        self.callback = PROJECTION(self.project)

    def check_projection(self):
        # Include multiple tiles and partial tiles.
        rows, columns, width = 17, 19, 21
        source = (C.c_float * (rows * width))(*(float(i % 7 - 3) for i in range(rows * width)))
        matrix = (C.c_float * (columns * width))(*(float(i % 5 - 2) for i in range(columns * width)))
        output = (C.c_float * (rows * columns))()
        weights = self.upload_weights(C.addressof(matrix), C.sizeof(matrix))
        try:
            self.run(C.addressof(source), weights, C.addressof(output), rows, columns, width)
            for row in range(rows):
                for column in range(columns):
                    expected = sum(source[row * width + k] * matrix[column * width + k] for k in range(width))
                    if output[row * columns + column] != expected:
                        raise GpuError("GPU projection produced an incorrect result")
        finally:
            self.release_weight(weights)

    def project(self, key, source, weights, output, rows, columns, width):
        if self.failure:
            return 0
        try:
            started = time.perf_counter_ns()
            matrix = self.weights.get(key)
            if matrix is None:
                if not weights:
                    return 2  # Request the matrix only once for this layer.
                matrix = self.upload_weights(weights, columns * width * 4)
                self.weights[key] = matrix
                self.transfer_bytes += columns * width * 4
            self.run(source, matrix, output, rows, columns, width)
            self.launches += 1
            self.transfer_bytes += rows * (width + columns) * 4
            self.projection_ns += time.perf_counter_ns() - started
            return 1
        except Exception as error:
            # Exceptions must never propagate across the C callback boundary.
            self.failure = error if isinstance(error, GpuError) else GpuError(str(error))
            return 0

    def clear_weights(self):
        for matrix in self.weights.values():
            self.release_weight(matrix)
        self.weights.clear()
