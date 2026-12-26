package com.example.orders.controller;

import com.example.orders.ai.support.SupportTicketService;
import com.example.orders.security.CurrentUser;
import com.example.orders.service.IfMatch;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * The support team's queue of tickets from the customers' chats. Admins only (/api/admin/**). Each change may
 * send the ticket version the admin saw in If-Match ("3"); a ticket changed since answers 409.
 */
@RestController
@RequestMapping("/api/admin/support-tickets")
public class AdminSupportTicketController {

    private final SupportTicketService tickets;
    private final CurrentUser currentUser;

    public AdminSupportTicketController(SupportTicketService tickets, CurrentUser currentUser) {
        this.tickets = tickets;
        this.currentUser = currentUser;
    }

    /** Open and assigned first, oldest first; ?status=OPEN|ASSIGNED|RESOLVED to filter */
    @GetMapping
    public List<SupportTicketService.Ticket> list(@RequestParam(required = false) SupportTicketService.Status status) {
        return tickets.tickets(status);
    }

    /** One ticket with the conversation it came from */
    @GetMapping("/{ticketId}")
    public SupportTicketService.Ticket get(@PathVariable String ticketId) {
        return tickets.ticket(ticketId);
    }

    @PostMapping("/{ticketId}/assign")
    public SupportTicketService.Ticket assign(@PathVariable String ticketId,
                                              @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        return tickets.assign(ticketId, currentUser.require().userId(), IfMatch.version(ifMatch));
    }

    /** {"text": "..."} -> shown to the customer with the ticket, and sent to them */
    @PostMapping("/{ticketId}/reply")
    public SupportTicketService.Ticket reply(@PathVariable String ticketId, @RequestBody SupportTicketService.Reply reply,
                                             @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        return tickets.reply(ticketId, currentUser.require().userId(), reply, IfMatch.version(ifMatch));
    }

    @PostMapping("/{ticketId}/resolve")
    public SupportTicketService.Ticket resolve(@PathVariable String ticketId,
                                               @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        return tickets.resolve(ticketId, currentUser.require().userId(), IfMatch.version(ifMatch));
    }
}
