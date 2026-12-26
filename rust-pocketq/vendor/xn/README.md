xn 0.2.16 (https://github.com/LaurentMazare/xn, MIT/Apache-2.0) with one addition for TeraTTS:
`threadpool::restart()` ends the pool's workers, the next operator builds a pool as wide as
`get_num_threads()` says then. Without it the number of threads was fixed for the whole life of the process.
Only what the CPU build needs is here (no CUDA, Metal, Vulkan, WebGPU kernels, no examples).
