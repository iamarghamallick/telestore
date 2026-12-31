package com.argha.telestore.controller;

import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.AccountSharing;
import com.argha.telestore.service.EditorUploads;
import com.argha.telestore.service.AccountSharing.SharedDelivery;
import com.argha.telestore.service.AccountSharing.Access;
import com.argha.telestore.service.VaultSharing.*;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/account-encryption/sharing")
public class AccountSharingController {
    private final AccountSharing service;

    private final EditorUploads edits;
    public AccountSharingController(AccountSharing service,EditorUploads edits){this.service=service;this.edits=edits;}

    @GetMapping("/sync")
    public List<AccountSharing.Pending> pending(@AuthenticationPrincipal CustomUserDetails user) {
        return service.pending(user.getUserId());
    }

    @PostMapping("/sync")
    public void bind(@AuthenticationPrincipal CustomUserDetails user,@RequestBody AccountSharing.Binding binding) {
        service.bind(user.getUserId(),binding);
    }

    @PostMapping("/edits/{grant}")
    public EditorUploads.Ticket start(@AuthenticationPrincipal CustomUserDetails user,
            @RequestHeader(value="X-Share-Link",required=false) String token,@PathVariable String grant,
            @RequestBody EditorUploads.Start body) {
        return edits.start(new EditorUploads.Access(user.getUserId(),grant,token),body);
    }

    @PostMapping("/edits/{grant}/{id}/{part}")
    public void upload(@AuthenticationPrincipal CustomUserDetails user,
            @RequestHeader(value="X-Share-Link",required=false) String token,@PathVariable String grant,
            @PathVariable String id,@PathVariable int part,
            @RequestParam("file") org.springframework.web.multipart.MultipartFile file) throws java.io.IOException {
        edits.upload(new EditorUploads.Access(user.getUserId(),grant,token),id,part,file);
    }

    @GetMapping("/edits/{grant}/{id}/{part}")
    public byte[] read(@AuthenticationPrincipal CustomUserDetails user,
            @RequestHeader(value="X-Share-Link",required=false) String token,@PathVariable String grant,
            @PathVariable String id,@PathVariable int part) {
        return edits.read(new EditorUploads.Access(user.getUserId(),grant,token),id,part);
    }

    @PostMapping("/edits/{grant}/{id}/finish")
    public void finish(@AuthenticationPrincipal CustomUserDetails user,
            @RequestHeader(value="X-Share-Link",required=false) String token,@PathVariable String grant,
            @PathVariable String id) {
        edits.finish(new EditorUploads.Access(user.getUserId(),grant,token),id);
    }

    @DeleteMapping("/edits/{grant}/{id}")
    public void cancel(@AuthenticationPrincipal CustomUserDetails user,
            @RequestHeader(value="X-Share-Link",required=false) String token,@PathVariable String grant,
            @PathVariable String id) {
        edits.cancel(new EditorUploads.Access(user.getUserId(),grant,token),id);
    }


    @ModelAttribute
    public void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL,"private, no-store");
        response.setHeader("X-Content-Type-Options","nosniff");
    }

    public record Address(String email) {}

    @GetMapping("/identity")
    public Identity identity(@AuthenticationPrincipal CustomUserDetails user) {
        return service.identity(user.getUserId());
    }

    @PostMapping("/identity")
    public void publish(@AuthenticationPrincipal CustomUserDetails user,@RequestParam String keyId,
                        @RequestBody Identity identity) {
        service.publish(user.getUserId(),keyId,identity);
    }

    @PostMapping("/lookup")
    public Contact lookup(@AuthenticationPrincipal CustomUserDetails user,@RequestBody Address address) {
        return service.lookup(user.getUserId(),address.email());
    }

    @GetMapping("/files/{id}")
    public List<Access> access(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String id) {
        return service.access(user.getUserId(),id);
    }
    @GetMapping("/folders/{id}")
    public AccountSharing.Plan folder(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String id) {
        return service.plan(user.getUserId(),id);
    }

    @PostMapping("/{kind:files|folders}/{id}")
    public List<Access> invite(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String kind,
                               @PathVariable String id,@RequestBody AccountSharing.Request request) {
        return service.invite(user.getUserId(),id,kind.equals("folders"),request);
    }

    @PutMapping("/{kind:files|folders}/{id}/{grant}")
    public List<Access> change(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String kind,
                               @PathVariable String id,@PathVariable String grant,@RequestBody AccountSharing.Policy policy) {
        return service.change(user.getUserId(),id,kind.equals("folders"),grant,policy);
    }

    @DeleteMapping("/{kind:files|folders}/{id}/{grant}")
    public List<Access> revoke(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String kind,
                               @PathVariable String id,@PathVariable String grant) {
        return service.change(user.getUserId(),id,kind.equals("folders"),grant,null);
    }

    public record Rename(String alias) {}
    @PatchMapping("/inbox/{grant}/{file}")
    public void rename(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String grant,
                       @PathVariable String file,@RequestBody Rename body) {
        service.rename(user.getUserId(),null,grant,file,body.alias());
    }
    @PatchMapping("/link/{grant}/{file}")
    public void publicRename(@RequestHeader("X-Share-Link") String token,@PathVariable String grant,
                             @PathVariable String file,@RequestBody Rename body) {
        service.rename(null,token,grant,file,body.alias());
    }

    @GetMapping("/inbox")
    public List<SharedDelivery> inbox(@AuthenticationPrincipal CustomUserDetails user) {
        return service.inbox(user.getUserId());
    }

    @GetMapping(value="/inbox/{grant}/{file}",produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public byte[] inboxPart(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String grant,
                            @PathVariable String file,@RequestParam int part) {
        return service.download(user.getUserId(),null,grant,file,part);
    }

    @GetMapping("/link/{grant}")
    public SharedDelivery link(@RequestHeader("X-Share-Link") String token,@PathVariable String grant) {
        return service.link(grant,token);
    }

    @GetMapping(value="/link/{grant}/{file}",produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public byte[] linkPart(@RequestHeader("X-Share-Link") String token,@PathVariable String grant,
                           @PathVariable String file,@RequestParam int part) {
        return service.download(null,token,grant,file,part);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Void> failure(Exception error) {
        if(error instanceof ResponseStatusException e) return ResponseEntity.status(e.getStatusCode()).build();
        if(error instanceof DuplicateKeyException) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        if(error instanceof org.springframework.web.ErrorResponse e) return ResponseEntity.status(e.getStatusCode()).build();
        return ResponseEntity.internalServerError().build();
    }
}
