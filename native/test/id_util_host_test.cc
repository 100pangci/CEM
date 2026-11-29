// Host conformance test for the independently built official CRX ID code.
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <string>
#include <string_view>
#include <vector>

#include "base/files/file_path.h"
#include "components/crx_file/id_util.h"

namespace {

int g_failures = 0;

void Check(bool condition, const std::string& name, const std::string& detail) {
  if (condition) {
    return;
  }
  std::fprintf(stderr, "FAIL %s: %s\n", name.c_str(), detail.c_str());
  ++g_failures;
}

std::string HexDecode(const std::string& hex) {
  static constexpr char kHex[] = "0123456789abcdef";
  if (hex.size() % 2 != 0) {
    return {};
  }
  std::string out;
  out.reserve(hex.size() / 2);
  for (size_t i = 0; i < hex.size(); i += 2) {
    int high = -1;
    int low = -1;
    for (int j = 0; j < 16; ++j) {
      if (hex[i] == kHex[j] || hex[i] == kHex[j] - 'a' + 'A') {
        high = j;
      }
      if (hex[i + 1] == kHex[j] || hex[i + 1] == kHex[j] - 'a' + 'A') {
        low = j;
      }
    }
    if (high < 0 || low < 0) {
      return {};
    }
    out.push_back(static_cast<char>((high << 4) | low));
  }
  return out;
}

std::vector<std::string> SplitTabs(const std::string& line) {
  std::vector<std::string> fields;
  size_t start = 0;
  while (start <= line.size()) {
    const size_t end = line.find('\t', start);
    if (end == std::string::npos) {
      fields.push_back(line.substr(start));
      break;
    }
    fields.push_back(line.substr(start, end - start));
    start = end + 1;
  }
  return fields;
}

void CheckVectors(const char* path) {
  std::ifstream file(path);
  if (!file) {
    Check(false, "vectors", std::string("cannot open ") + path);
    return;
  }
  std::string line;
  size_t index = 0;
  while (std::getline(file, line)) {
    if (line.empty() || line[0] == '#') {
      continue;
    }
    const std::vector<std::string> fields = SplitTabs(line);
    if (fields.size() != 3) {
      Check(false, "vectors", "malformed line " + std::to_string(index));
      continue;
    }
    const std::string input = HexDecode(fields[1]);
    const std::string id = crx_file::id_util::GenerateId(input);
    Check(id == fields[2], fields[0], "got " + id + ", expected " + fields[2]);
    Check(crx_file::id_util::IdIsValid(fields[2]), fields[0] + ".valid", "");
    ++index;
  }
  Check(index > 0, "vectors", "no vectors loaded");
}

}  // namespace

int main(int argc, char** argv) {
  if (argc != 2) {
    std::fprintf(stderr, "usage: %s extension-id-vectors.tsv\n", argv[0]);
    return 2;
  }

  // Official vectors from components/crx_file/id_util_unittest.cc at the
  // pinned Chromium tag. See native/third_party/chromium/UPSTREAM.json.
  constexpr uint8_t kPublicKeyInfo[] = {
      0x30, 0x81, 0x9f, 0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86, 0x48, 0x86,
      0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00, 0x03, 0x81, 0x8d, 0x00,
      0x30, 0x81, 0x89, 0x02, 0x81, 0x81, 0x00, 0xb8, 0x7f, 0x2b, 0x20,
      0xdc, 0x7c, 0x9b, 0x0c, 0xdc, 0x51, 0x61, 0x99, 0x0d, 0x36, 0x0f,
      0xd4, 0x66, 0x88, 0x08, 0x55, 0x84, 0xd5, 0x3a, 0xbf, 0x2b, 0xa4,
      0x64, 0x85, 0x7b, 0x0c, 0x04, 0x13, 0x3f, 0x8d, 0xf4, 0xbc, 0x38,
      0x0d, 0x49, 0xfe, 0x6b, 0xc4, 0x5a, 0xb0, 0x40, 0x53, 0x3a, 0xd7,
      0x66, 0x09, 0x0f, 0x9e, 0x36, 0x74, 0x30, 0xda, 0x8a, 0x31, 0x4f,
      0x1f, 0x14, 0x50, 0xd7, 0xc7, 0x20, 0x94, 0x17, 0xde, 0x4e, 0xb9,
      0x57, 0x5e, 0x7e, 0x0a, 0xe5, 0xb2, 0x65, 0x7a, 0x89, 0x4e, 0xb6,
      0x47, 0xff, 0x1c, 0xbd, 0xb7, 0x38, 0x13, 0xaf, 0x47, 0x85, 0x84,
      0x32, 0x33, 0xf3, 0x17, 0x49, 0xbf, 0xe9, 0x96, 0xd0, 0xd6, 0x14,
      0x6f, 0x13, 0x8d, 0xc5, 0xfc, 0x2c, 0x72, 0xba, 0xac, 0xea, 0x7e,
      0x18, 0x53, 0x56, 0xa6, 0x83, 0xa2, 0xce, 0x93, 0x93, 0xe7, 0x1f,
      0x0f, 0xe6, 0x0f, 0x02, 0x03, 0x01, 0x00, 0x01,
  };
  using crx_file::id_util::GenerateId;
  using crx_file::id_util::GenerateIdForPath;
  using crx_file::id_util::GenerateIdFromHash;
  using crx_file::id_util::GenerateIdFromHex;
  using crx_file::id_util::HashedIdInHex;
  using crx_file::id_util::HashedIdInHexSha256;
  using crx_file::id_util::IdIsValid;

  Check(GenerateId(base::span<const uint8_t>(
            kPublicKeyInfo, sizeof(kPublicKeyInfo))) ==
            "melddjfinppjdikinhbgehiennejpfhp",
        "official.publicKey", "");
  Check(GenerateId(std::string_view("test")) ==
            "jpignaibiiemhngfjkcpokkamffknabf",
        "official.test", "");
  Check(GenerateId(std::string_view("_")) ==
            "ncocknphbhhlhkikpnnlmbcnbgdempcd",
        "official.underscore", "");
  Check(GenerateId(std::string_view(
            "this_string_is_longer_than_a_single_sha256_hash_digest")) ==
            "jimneklojkjdibfkgiiophfhjhbdgcfi",
        "official.long", "");
  Check(GenerateIdFromHash(base::span<const uint8_t>(
            kPublicKeyInfo, sizeof(kPublicKeyInfo))) ==
            "daibjpdaanagajckigeiigphanababab",
        "official.fromHash", "");
  Check(GenerateIdFromHex(
            "1913a5e0a6cad30b6f03e176177e0d7ed62c5d6700a9c66da556d7c3f5d6a47e") ==
            "bjbdkfoakgmkndalgpadobhgbhhoanhongcmfnghaakjmggnkffgnhmdpfngkeho",
        "official.fromHex", "");
  Check(GenerateIdForPath(base::FilePath("/path/to/file.ext")) ==
            "lnkgfdknojmdambfcanadbhmfjfljobb",
        "official.path", "");
  Check(HashedIdInHex("abcdefghijklmnopabcdefghijklmnop") ==
            "ACD66AF886BA7B085B41B4382BC39D1855BC18FE",
        "official.sha1", "");
  Check(HashedIdInHexSha256("abcdefghijklmnopabcdefghijklmnop") ==
            "DF43A9994ADFFA1484525827764397252D90EF618363E5D381A158AC38B11A8A",
        "official.sha256", "");
  Check(IdIsValid("abcdefghijklmnopabcdefghijklmnop"), "official.valid", "");
  Check(IdIsValid("ABCDEFGHIJKLMNOPABCDEFGHIJKLMNOP"),
        "official.validUpper", "");
  Check(!IdIsValid("abcdefghijklmnopabcdefghijklmnoq"),
        "official.invalidLetter", "");
  Check(!IdIsValid("abcdefghijklmnop"), "official.invalidLength", "");

  CheckVectors(argv[1]);

  if (g_failures != 0) {
    std::fprintf(stderr, "%d failure(s)\n", g_failures);
    return 1;
  }
  std::printf("cem_crx_id host conformance: PASS\n");
  return 0;
}
