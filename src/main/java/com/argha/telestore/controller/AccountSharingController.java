package com.argha.telestore.controller;

import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.AccountSharing;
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

    public AccountSharingController(AccountSharing service){this.service=service;}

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
    public List<Delivery> inbox(@AuthenticationPrincipal CustomUserDetails user) {
        return service.inbox(user.getUserId());
    }

    @GetMapping(value="/inbox/{grant}/{file}",produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public byte[] inboxPart(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String grant,
                            @PathVariable String file,@RequestParam int part) {
        return service.download(user.getUserId(),null,grant,file,part);
    }

    @GetMapping("/link/{grant}")
    public Delivery link(@RequestHeader("X-Share-Link") String token,@PathVariable String grant) {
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
