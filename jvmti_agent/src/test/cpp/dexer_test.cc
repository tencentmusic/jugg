#include "slicer/code_ir.h"
#include "slicer/dex_bytecode.h"
#include "slicer/dex_format.h"
#include "slicer/dex_ir.h"
#include "slicer/dex_ir_builder.h"
#include "slicer/instrumentation.h"
#include "slicer/reader.h"
#include "slicer/writer.h"

#include <cstdlib>
#include <cstring>
#include <iostream>
#include <memory>
#include <string>
#include <vector>

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                     \
  do {                                                                        \
    if (!(cond)) {                                                            \
      std::cerr << "[FAIL] " << __FILE__ << ":" << __LINE__                   \
                << " expected true: " << #cond << std::endl;                  \
      ++g_failures;                                                           \
      return;                                                                 \
    }                                                                         \
  } while (0)

#define EXPECT_EQ(expected, actual)                                           \
  do {                                                                        \
    auto _exp = (expected);                                                   \
    auto _act = (actual);                                                     \
    if (!(_exp == _act)) {                                                    \
      std::cerr << "[FAIL] " << __FILE__ << ":" << __LINE__ << " expected "   \
                << _exp << " but got " << _act << " (" << #expected           \
                << " == " << #actual << ")" << std::endl;                     \
      ++g_failures;                                                           \
      return;                                                                 \
    }                                                                         \
  } while (0)

class VectorAllocator : public dex::Writer::Allocator {
 public:
  void* Allocate(size_t size) override {
    buffer_.resize(size);
    return buffer_.data();
  }

  void Free(void* ptr) override {
    if (ptr == buffer_.data()) {
      buffer_.clear();
    }
  }

  const std::vector<dex::u1>& Bytes() const { return buffer_; }

 private:
  std::vector<dex::u1> buffer_;
};

// Build a minimal valid DEX image with one class containing:
//   - public Object getValue(String)  (instance method)
//   - public static Object staticGet(int) (static method)
// Both methods execute: const/4 v0, 0; return-object v0.
std::vector<dex::u1> BuildSampleDex(const char magic[8]) {
  auto dex_ir = std::make_shared<ir::DexFile>();
  dex_ir->magic = slicer::MemView(magic, 8);

  ir::Builder builder(dex_ir);
  ir::Type* target_type = builder.GetType("Lcom/example/Target;");
  ir::Type* object_type = builder.GetType("Ljava/lang/Object;");
  ir::Type* string_type = builder.GetType("Ljava/lang/String;");
  ir::Type* int_type = builder.GetType("I");

  ir::Class* target_class = dex_ir->Alloc<ir::Class>();
  target_class->type = target_type;
  target_class->super_class = object_type;
  target_class->access_flags = dex::kAccPublic;
  target_type->class_def = target_class;

  // Bytecode: const/4 v0, #0 (0x0012); return-object v0 (0x0011).
  static const dex::u2 kReturnNullInsns[2] = {0x0012, 0x0011};

  // Virtual instance method: Object getValue(String)
  // registers = 3 (v0 local, v1 this, v2 arg0), ins_count = 2, outs_count = 0.
  ir::Proto* instance_proto =
      builder.GetProto(object_type, builder.GetTypeList({string_type}));
  ir::MethodDecl* instance_decl = builder.GetMethodDecl(
      builder.GetAsciiString("getValue"), instance_proto, target_type);
  ir::Code* instance_code = dex_ir->Alloc<ir::Code>();
  instance_code->registers = 3;
  instance_code->ins_count = 2;
  instance_code->outs_count = 0;
  instance_code->instructions =
      slicer::ArrayView<const dex::u2>(kReturnNullInsns, 2);

  ir::EncodedMethod* instance_method = dex_ir->Alloc<ir::EncodedMethod>();
  instance_method->decl = instance_decl;
  instance_method->code = instance_code;
  instance_method->access_flags = dex::kAccPublic;
  target_class->virtual_methods.push_back(instance_method);

  // Direct static method: static Object staticGet(int)
  // registers = 2 (v0 local, v1 arg0), ins_count = 1, outs_count = 0.
  ir::Proto* static_proto =
      builder.GetProto(object_type, builder.GetTypeList({int_type}));
  ir::MethodDecl* static_decl = builder.GetMethodDecl(
      builder.GetAsciiString("staticGet"), static_proto, target_type);
  ir::Code* static_code = dex_ir->Alloc<ir::Code>();
  static_code->registers = 2;
  static_code->ins_count = 1;
  static_code->outs_count = 0;
  static_code->instructions =
      slicer::ArrayView<const dex::u2>(kReturnNullInsns, 2);

  ir::EncodedMethod* static_method = dex_ir->Alloc<ir::EncodedMethod>();
  static_method->decl = static_decl;
  static_method->code = static_code;
  static_method->access_flags = dex::kAccPublic | dex::kAccStatic;
  target_class->direct_methods.push_back(static_method);

  VectorAllocator allocator;
  size_t image_size = 0;
  dex::Writer writer(dex_ir);
  dex::u1* raw = writer.CreateImage(&allocator, &image_size);
  if (raw == nullptr || image_size == 0) {
    return {};
  }
  return allocator.Bytes();
}

void TestHeaderGetVersion() {
  EXPECT_EQ(35u, dex::Header::GetVersion("dex\n035\0"));
  EXPECT_EQ(39u, dex::Header::GetVersion("dex\n039\0"));
  EXPECT_EQ(40u, dex::Header::GetVersion("dex\n040\0"));
  EXPECT_EQ(41u, dex::Header::GetVersion("dex\n041\0"));

  // Missing trailing NUL or non-digit version field must return 0.
  EXPECT_EQ(0u, dex::Header::GetVersion("dex\n041X"));
  EXPECT_EQ(0u, dex::Header::GetVersion("dex\nabc\0"));
  EXPECT_EQ(0u, dex::Header::GetVersion("dex\n000\0"));
}

void TestV35RoundTripAndChecksum() {
  static const char kMagicV35[8] = {'d', 'e', 'x', '\n', '0', '3', '5', '\0'};
  std::vector<dex::u1> dex_bytes = BuildSampleDex(kMagicV35);
  EXPECT_TRUE(!dex_bytes.empty());

  dex::Reader reader(dex_bytes.data(), dex_bytes.size());
  const dex::Header* header = reader.Header();
  EXPECT_EQ(35u, header->GetVersion());
  EXPECT_EQ(dex::Header::kV40Size, header->header_size);
  EXPECT_EQ(0u, header->ContainerOff());
  EXPECT_EQ(header->file_size, header->ContainerSize());
  EXPECT_EQ(dex::ComputeChecksum(header), header->checksum);

  dex::u4 class_idx = reader.FindClassIndex("Lcom/example/Target;");
  EXPECT_TRUE(class_idx != dex::kNoIndex);
  reader.CreateClassIr(class_idx);

  VectorAllocator out_alloc;
  size_t out_size = 0;
  dex::Writer writer(reader.GetIr());
  dex::u1* out = writer.CreateImage(&out_alloc, &out_size);
  EXPECT_TRUE(out != nullptr);
  EXPECT_TRUE(out_size > dex::Header::kV40Size);

  dex::Reader reparsed(out_alloc.Bytes().data(), out_alloc.Bytes().size());
  EXPECT_EQ(35u, reparsed.Header()->GetVersion());
  EXPECT_EQ(dex::ComputeChecksum(reparsed.Header()), reparsed.Header()->checksum);
  EXPECT_TRUE(reparsed.FindClassIndex("Lcom/example/Target;") != dex::kNoIndex);
}

void TestV41SingleAndMultiDexContainerRoundTrip() {
  static const char kMagicV41[8] = {'d', 'e', 'x', '\n', '0', '4', '1', '\0'};
  std::vector<dex::u1> single_v41 = BuildSampleDex(kMagicV41);
  EXPECT_TRUE(!single_v41.empty());

  // Verify standalone v41 DEX header invariants.
  {
    dex::Reader single_reader(single_v41.data(), single_v41.size());
    const dex::Header* hdr = single_reader.Header();
    EXPECT_EQ(41u, hdr->GetVersion());
    EXPECT_EQ(dex::Header::kV41Size, hdr->header_size);
    EXPECT_EQ(0u, hdr->ContainerOff());
    EXPECT_EQ(hdr->file_size, hdr->ContainerSize());
    EXPECT_EQ(0u, hdr->data_off);
    EXPECT_EQ(0u, hdr->data_size);
    EXPECT_EQ(dex::ComputeChecksum(hdr), hdr->checksum);
  }

  // Build an Android 15+ v41 multi-DEX container where the second DEX header sits at
  // container_off > 0 and references shared string/type/class/code sections anchored at
  // container offset 0. Reader must adjust image_ -= ContainerOff() and size_ = ContainerSize().
  const dex::u4 container_off = static_cast<dex::u4>(single_v41.size());
  EXPECT_EQ(0u, container_off % 4);
  const dex::u4 total_container_size =
      container_off + static_cast<dex::u4>(dex::Header::kV41Size);

  std::vector<dex::u1> container(total_container_size, 0);
  std::memcpy(container.data(), single_v41.data(), single_v41.size());

  // Copy the v41 header to container_off and update container metadata.
  auto* second_header =
      reinterpret_cast<dex::Header*>(container.data() + container_off);
  std::memcpy(second_header, single_v41.data(), dex::Header::kV41Size);
  second_header->file_size = static_cast<dex::u4>(dex::Header::kV41Size);
  second_header->SetContainer(container_off, total_container_size);
  second_header->checksum = dex::ComputeChecksum(second_header);

  // Pass the slice starting at the second DEX header, matching ART/JVMTI callback semantics.
  dex::Reader container_reader(
      container.data() + container_off, container.size() - container_off);
  EXPECT_EQ(41u, container_reader.Header()->GetVersion());
  EXPECT_EQ(container_off, container_reader.Header()->ContainerOff());
  EXPECT_EQ(total_container_size, container_reader.Header()->ContainerSize());
  EXPECT_TRUE(container_reader.FindClassIndex("Lcom/example/Target;") != dex::kNoIndex);

  container_reader.CreateFullIr();
  VectorAllocator rewritten_alloc;
  size_t rewritten_size = 0;
  dex::Writer writer(container_reader.GetIr());
  dex::u1* rewritten = writer.CreateImage(&rewritten_alloc, &rewritten_size);
  EXPECT_TRUE(rewritten != nullptr);

  // Writer must emit a valid standalone v41 single-DEX with container_off == 0.
  dex::Reader reparsed(rewritten_alloc.Bytes().data(), rewritten_alloc.Bytes().size());
  const dex::Header* reparsed_hdr = reparsed.Header();
  EXPECT_EQ(41u, reparsed_hdr->GetVersion());
  EXPECT_EQ(dex::Header::kV41Size, reparsed_hdr->header_size);
  EXPECT_EQ(0u, reparsed_hdr->ContainerOff());
  EXPECT_EQ(reparsed_hdr->file_size, reparsed_hdr->ContainerSize());
  EXPECT_EQ(dex::ComputeChecksum(reparsed_hdr), reparsed_hdr->checksum);
  EXPECT_TRUE(reparsed.FindClassIndex("Lcom/example/Target;") != dex::kNoIndex);
}

void VerifyEarlyReturnBytecodes(
    const std::vector<dex::u1>& instrumented_dex,
    const ir::MethodId& target_method_id,
    const std::string& expected_hook_class,
    const std::string& expected_hook_name,
    const std::string& expected_hook_signature) {
  dex::Reader reader(instrumented_dex.data(), instrumented_dex.size());
  reader.CreateFullIr();
  auto dex_ir = reader.GetIr();
  ir::Builder builder(dex_ir);
  ir::EncodedMethod* method = builder.FindMethod(target_method_id);
  EXPECT_TRUE(method != nullptr);

  lir::CodeIr code_ir(method, dex_ir);
  std::vector<lir::Bytecode*> bytecodes;
  for (auto instr : code_ir.instructions) {
    auto* bc = dynamic_cast<lir::Bytecode*>(instr);
    if (bc != nullptr) {
      bytecodes.push_back(bc);
    }
  }

  // Expected leading sequence inserted by EntryHookWithEarlyReturn:
  //   0: invoke-static/range {args...}, LHook;->onEntry(...)
  //   1: move-result-object vScratch
  //   2: if-eqz vScratch, :continue
  //   3: return-object vScratch
  //   4: const/4 v0, #0 (original body)
  //   5: return-object v0 (original body)
  EXPECT_EQ(6u, bytecodes.size());
  EXPECT_EQ(dex::OP_INVOKE_STATIC_RANGE, bytecodes[0]->opcode);
  EXPECT_EQ(dex::OP_MOVE_RESULT_OBJECT, bytecodes[1]->opcode);
  EXPECT_EQ(dex::OP_IF_EQZ, bytecodes[2]->opcode);
  EXPECT_EQ(dex::OP_RETURN_OBJECT, bytecodes[3]->opcode);
  EXPECT_EQ(dex::OP_CONST_4, bytecodes[4]->opcode);
  EXPECT_EQ(dex::OP_RETURN_OBJECT, bytecodes[5]->opcode);

  auto* hook_method = bytecodes[0]->CastOperand<lir::Method>(1)->ir_method;
  EXPECT_EQ(expected_hook_class, std::string(hook_method->parent->descriptor->c_str()));
  EXPECT_EQ(expected_hook_name, std::string(hook_method->name->c_str()));
  EXPECT_EQ(expected_hook_signature, hook_method->prototype->Signature());

  // Scratch register must be consistent across move-result-object, if-eqz, and early return-object.
  dex::u4 scratch_reg = bytecodes[1]->CastOperand<lir::VReg>(0)->reg;
  EXPECT_EQ(scratch_reg, bytecodes[2]->CastOperand<lir::VReg>(0)->reg);
  EXPECT_EQ(scratch_reg, bytecodes[3]->CastOperand<lir::VReg>(0)->reg);
}

void TestEntryHookWithEarlyReturnInstanceAndStatic() {
  static const char kMagicV41[8] = {'d', 'e', 'x', '\n', '0', '4', '1', '\0'};
  std::vector<dex::u1> base_dex = BuildSampleDex(kMagicV41);
  EXPECT_TRUE(!base_dex.empty());

  dex::Reader reader(base_dex.data(), base_dex.size());
  reader.CreateFullIr();
  auto dex_ir = reader.GetIr();

  // Instrument instance method: forwards explicit `this` + original String arg.
  {
    slicer::MethodInstrumenter mi(dex_ir);
    auto* scratch = mi.AddTransformation<slicer::AllocateScratchRegs>(1);
    mi.AddTransformation<slicer::EntryHookWithEarlyReturn>(
        ir::MethodId("Lcom/example/Hook;", "onInstance"), scratch);
    EXPECT_TRUE(mi.InstrumentMethod(
        ir::MethodId("Lcom/example/Target;", "getValue", "(Ljava/lang/String;)Ljava/lang/Object;")));
  }

  // Instrument static method: forwards original int arg only (no `this`).
  {
    slicer::MethodInstrumenter mi(dex_ir);
    auto* scratch = mi.AddTransformation<slicer::AllocateScratchRegs>(1);
    mi.AddTransformation<slicer::EntryHookWithEarlyReturn>(
        ir::MethodId("Lcom/example/Hook;", "onStatic"), scratch);
    EXPECT_TRUE(mi.InstrumentMethod(
        ir::MethodId("Lcom/example/Target;", "staticGet", "(I)Ljava/lang/Object;")));
  }

  VectorAllocator out_alloc;
  size_t out_size = 0;
  dex::Writer writer(dex_ir);
  dex::u1* out = writer.CreateImage(&out_alloc, &out_size);
  EXPECT_TRUE(out != nullptr);
  EXPECT_TRUE(out_size > dex::Header::kV41Size);

  VerifyEarlyReturnBytecodes(
      out_alloc.Bytes(),
      ir::MethodId("Lcom/example/Target;", "getValue", "(Ljava/lang/String;)Ljava/lang/Object;"),
      "Lcom/example/Hook;",
      "onInstance",
      "(Lcom/example/Target;Ljava/lang/String;)Ljava/lang/Object;");

  VerifyEarlyReturnBytecodes(
      out_alloc.Bytes(),
      ir::MethodId("Lcom/example/Target;", "staticGet", "(I)Ljava/lang/Object;"),
      "Lcom/example/Hook;",
      "onStatic",
      "(I)Ljava/lang/Object;");
}

}  // namespace

int main() {
  TestHeaderGetVersion();
  TestV35RoundTripAndChecksum();
  TestV41SingleAndMultiDexContainerRoundTrip();
  TestEntryHookWithEarlyReturnInstanceAndStatic();

  if (g_failures != 0) {
    std::cerr << "dexer_test FAILED with " << g_failures << " failure(s)." << std::endl;
    return EXIT_FAILURE;
  }
  std::cout << "dexer_test PASSED (4 test suites)." << std::endl;
  return EXIT_SUCCESS;
}
