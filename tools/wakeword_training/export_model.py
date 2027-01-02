"""Export a single int8 ESP-NN delegate and compare its reference with the C runner."""

import numpy as np
import torch

from c_ext.build import ET
from mixednet import SCALE, STATES, zeros


def int8_graph(model, clips):
    from executorch.backends.espressif import EspNNQuantizer
    from torchao.quantization.pt2e.quantize_pt2e import convert_pt2e, prepare_pt2e

    example = (clips[:1, :, :3], *zeros())
    prepared = prepare_pt2e(torch.export.export(model, example).module(), EspNNQuantizer())
    for obs in prepared.modules():
        if getattr(obs, "qscheme", None) == torch.per_channel_symmetric:
            obs.eps.fill_(torch.finfo(torch.float32).eps)
    # Histories for calibration come from the float network, including its silent prefix.
    for clip in clips:
        state = zeros()
        for x in clip[None].split(3, dim=2):
            _, *state = prepared(x, *state)

    # cat and slice observers share a single range. Freeze the entire group,
    # including the history which carries the two preceding input frames.
    for node in prepared.graph.nodes:
        if node.op != "call_module" or not node.target.startswith("activation_post_process"):
            continue
        source = node.args[0]
        if source.op == "placeholder" and source.name == "x":
            scale = SCALE
        elif source.target == torch.ops.aten.sigmoid.default:
            scale = 1 / 256
        else:
            continue
        obs = prepared.get_submodule(node.target)
        obs.calculate_qparams = lambda s=scale: (torch.tensor([s]), torch.tensor([-128]))
    q = convert_pt2e(prepared)
    graph = q.graph
    ops = torch.ops.quantized_decomposed
    inputs = []
    for node in list(graph.nodes):
        if node.op == "call_module" and "guard" in node.target:
            graph.erase_node(node)
    for node in list(graph.nodes):
        if node.op == "placeholder":
            (quant,) = node.users
            if quant.target != ops.quantize_per_tensor.default:
                raise ValueError("Unquantized model input")
            inputs.append(quant.args[1:3])
            quant.replace_all_uses_with(node)
            graph.erase_node(quant)
        elif node.op == "output":
            outputs = node.args[0]
            if any(o.target != ops.dequantize_per_tensor.default for o in outputs):
                raise ValueError("Unquantized model output")
            if [o.args[1:3] for o in outputs[1:]] != inputs[1:]:
                raise ValueError("History qparams changed")
            if outputs[0].args[1:3] != (1 / 256, -128) or inputs[0] != (np.float32(SCALE).item(), -128):
                raise ValueError(f"Unexpected I/O qparams {inputs}, {outputs[0].args}")
            if any(zp != -128 for _, zp in inputs):
                raise ValueError("State zero is not -128")
            node.args = (tuple(o.args[0] for o in outputs),)
    graph.eliminate_dead_code()
    graph.lint()
    q.recompile()
    return q, inputs


def verify_pte(binary, scales):
    """Check the serialized program, including the delegate's internal I/O order."""
    from executorch.backends.espressif.serialization.xts3 import parse_graph
    from executorch.exir._serialize._program import deserialize_pte_binary
    from executorch.exir.schema import DelegateCall, ScalarType

    program = deserialize_pte_binary(binary).program
    (plan,) = program.execution_plan
    (delegate,) = plan.delegates
    (chain,) = plan.chains
    (instruction,) = chain.instructions
    call = instruction.instr_args
    if plan.name != "forward" or plan.operators or delegate.id != "EspNNBackend":
        raise ValueError("Unexpected execution plan")
    if not isinstance(call, DelegateCall) or call.delegate_index != 0:
        raise ValueError("Expected a single delegate instruction")
    payload = parse_graph(program.backend_delegate_data[delegate.processed.index].data)
    # The delegate emits the state slices before the probability. The outer
    # execution plan reorders these tensors to (p, h0, ..., h5).
    mapping = dict(zip(call.args, payload.inputs + payload.outputs, strict=True))
    states = [([1, c, t, 1], s) for (c, t), s in zip(STATES, scales, strict=True)]
    inputs = [([1, 40, 3, 1], np.float32(SCALE).item()), *states]
    outputs = [([1, 1], 1 / 256), *states]
    for indices, contract in ((plan.inputs, inputs), (plan.outputs, outputs)):
        for index, (shape, scale) in zip(indices, contract, strict=True):
            value = plan.values[index].val
            tensor = payload.tensors[mapping[index]]
            if (
                value.scalar_type != ScalarType.CHAR
                or value.sizes != shape
                or value.allocation_info is not None
            ):
                raise ValueError(f"Invalid external buffer {index}")
            if (tensor.shape, tensor.quant_scale, tensor.quant_zero_point) != (tuple(shape), scale, -128):
                raise ValueError(f"Invalid ESP-NN tensor {index}")


@torch.no_grad()
def export(model, clips, native, pcm, work, path):
    # Use the exact source revision for Python lowering. The wheel supplies flatc.
    import executorch

    src = work / f"executorch-{ET}"
    executorch.__path__ = [str(src), *executorch.__path__]
    from executorch.backends.espressif import to_espnn_edge
    from executorch.backends.espressif.reference.program_emulator import ProgramEmulator
    from executorch.exir import ExecutorchBackendConfig
    from executorch.exir.passes.memory_planning_pass import MemoryPlanningPass

    model.cpu().eval()
    expected = model.logits(clips[:1]).sigmoid()
    model.fold()
    states = zeros()
    actual = []
    for step in clips[:1].split(3, dim=2):
        p, *states = model(step, *states)
        actual.append(p)
    torch.testing.assert_close(torch.cat(actual, dim=1), expected, atol=2e-5, rtol=1e-4)

    q, params = int8_graph(model, clips)
    example = (torch.zeros((1, 40, 3, 1), dtype=torch.int8), *zeros(torch.int8))
    edge, report = to_espnn_edge(torch.export.export(q, example), allow_cpu_fallback=False)
    if report["cpu_ops"] or report["partitions"] != 1:
        raise ValueError(report)
    emulator = ProgramEmulator(edge.exported_program())
    state = zeros(torch.int8)
    reference = []
    frames = native.features(pcm)
    for chunk in frames[: len(frames) // 3 * 3].reshape(-1, 3, 40):
        x = torch.from_numpy(chunk.T.copy())[None, :, :, None]
        p, *state = emulator(x, *state)
        reference.append((p.item() + 128) / 256)
    if emulator.cpu_calls or emulator.delegate_calls != len(reference) or not reference:
        raise ValueError("Expected one delegate call per step")
    plan = MemoryPlanningPass(alloc_graph_input=False, alloc_graph_output=False)
    program = edge.to_executorch(ExecutorchBackendConfig(memory_planning_pass=plan))
    verify_pte(program.buffer, [scale for scale, _ in params[1:]])
    path.write_bytes(program.buffer)
    with native.runner(path) as stream:
        np.testing.assert_array_equal(stream(pcm), reference)
    return {
        "state": [
            {"shape": [1, c, t, 1], "dtype": "int8", "scale": s, "zero_point": z}
            for (c, t), (s, z) in zip(STATES, params[1:], strict=True)
        ],
        "parity_steps": len(reference),
    }
