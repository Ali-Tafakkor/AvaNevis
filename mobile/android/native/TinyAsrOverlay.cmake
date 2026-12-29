# Build an isolated, dependency-tracked copy for each ABI. The checkout
# verified by prepare_tinyasr.py stays pristine (including -PtinyAsrRoot).
cmake_minimum_required(VERSION 3.22)
file(GLOB_RECURSE sources RELATIVE "${SOURCE}" "${SOURCE}/src/*.rs")
foreach(name IN ITEMS Cargo.toml ${sources})
    if(NOT name MATCHES "^src/(lib|file|session)\\.rs$")
        configure_file("${SOURCE}/${name}" "${DEST}/${name}" COPYONLY)
    endif()
endforeach()
configure_file("${CMAKE_CURRENT_LIST_DIR}/repeat_recovery.rs" "${DEST}/src/recovery.rs" COPYONLY)

# Fail explicitly if a future upstream change invalidates a hook. Match
# individual lines so both LF and CRLF checkouts work.
function(insert_before name anchor code)
    file(READ "${SOURCE}/src/${name}.rs" original)
    string(FIND "${original}" "${anchor}" pos)
    string(FIND "${original}" "${anchor}" last REVERSE)
    if(pos EQUAL -1 OR NOT pos EQUAL last)
        message(FATAL_ERROR "TinyASR ${name}.rs does not match the pinned decoder")
    endif()
    string(REPLACE "${anchor}" "${code}${anchor}" modified "${original}")
    file(WRITE "${DEST}/src/${name}.rs" "${modified}")
endfunction()

insert_before(lib "mod session;" "mod recovery;\n")
insert_before(file "            if let (Some(t), Some(w)) = (heard, ws.last_mut()) {" [=[
            crate::recovery::recover(
                self.m, self.lang, self.beam,
                &self.audio[self.open0 * FR as usize..b * FR as usize],
                &self.vf[self.open0..b], self.open0, &mut ws,
            );
]=])
insert_before(session "        // a re-decode never takes words away:" [=[
        if final_pass {
            let from = self.open0 / FR;
            let (audio, vad) = self.frames(from, b);
            crate::recovery::recover(self.m, self.lang, beam, audio, vad, from as usize, &mut open);
        }
]=])
